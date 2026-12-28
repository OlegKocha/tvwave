package tv.tvwave.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChannelIdentityTest {
    private val id = "044831b0-2eb8-4769-b8f7-62c93c466bf1"
    private val source = EpgSource("91310bd8-4184-4789-a4f5-c68e98447921","EPG","https://example.invalid/epg")
    private fun playlist(vararg names: String, token: Int = 0): Playlist {
        val raw = "#EXTM3U\n" + names.mapIndexed { i,name ->
            "#EXTINF:-1 tvg-id=\"same\",Channel $name\nhttps://example.invalid/$i?token=$token\n"
        }.joinToString("")
        return Playlist(id,"Test","https://example.invalid/list",raw,M3u.parse(raw,id))
    }

    private val original = playlist("SD","HD","+2")
    private val hd = original.channels[1].id
    private val state = AppState(playlists=listOf(original),favourites=setOf(hd),history=listOf(hd),
        last=hd,epgSources=listOf(source),epgBindings=mapOf(hd to EpgBinding(source.id,"hd")),epgOffsets=mapOf(hd to 60))

    @Test fun reorderThenRemoveOtherVariantsAndRotateToken() {
        var current = state
        for (next in listOf(playlist("HD","+2","SD"), playlist("HD"), playlist("HD",token=1),
            playlist("SD","HD",token=2), playlist("+2","HD","SD",token=3))) {
            val result = PlaylistRefresh.merge(current,current.playlists.single(),next)
            result.checkReferences()
            current = StateCodec.decode(StateCodec.encode(result))
            assertEquals("Channel HD",current.channels.single { it.id==hd }.name)
            assertEquals(state.favourites,current.favourites)
            assertEquals(state.epgBindings,current.epgBindings)
            assertEquals(state.epgOffsets,current.epgOffsets)
            assertEquals(state.last,current.last)
            assertEquals(state.history,current.history)
            assertEquals(current,BackupFile.decode(BackupFile.encode(current)))
        }
    }

    @Test fun removedVariantIsNotTransferredToNeighbour() {
        val result = PlaylistRefresh.replace(state,listOf(playlist("SD","+2")))
        result.checkReferences()
        assertTrue(result.favourites.isEmpty())
        assertTrue(result.history.isEmpty())
        assertTrue(result.epgBindings.isEmpty())
        assertTrue(result.epgOffsets.isEmpty())
        assertEquals("",result.last)
    }

    @Test fun authenticatedSnapshotDropsOnlyDanglingReferences() {
        val bad = state.copy(favourites=setOf(hd,"gone"),last="gone",history=listOf("gone",hd),
            epgBindings=state.epgBindings+("gone" to EpgBinding(source.id,"gone")),epgOffsets=state.epgOffsets+("gone" to 30))
        val bytes = StateCodec.encode(bad)
        assertThrows(IllegalArgumentException::class.java) { bad.checkReferences() }
        assertThrows(UserError::class.java) { StateCodec.decode(bytes) }
        assertEquals(state.copy(last=""), StateCodec.decodeLocal(bytes))
        val future = JSONObject(String(bytes)).put("version",99).toString().toByteArray()
        assertThrows(UserError::class.java) { StateCodec.decodeLocal(future) }
    }

    @Test fun duplicateStoredIdCannotAliasAnotherChannel() {
        val json = JSONObject(String(StateCodec.encode(state)))
        json.getJSONArray("playlists").getJSONObject(0).put("stableIds",JSONObject().put("0",hd.substringAfter(':')))
        assertThrows(UserError::class.java) { StateCodec.decodeLocal(json.toString().toByteArray()) }
    }
}
