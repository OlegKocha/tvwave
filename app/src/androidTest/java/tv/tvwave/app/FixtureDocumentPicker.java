package tv.tvwave.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import java.io.File;
import java.util.Arrays;
import java.util.Comparator;

/** External picker fixture for TV images that only ship a DocumentsUI stub. */
public class FixtureDocumentPicker extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        setContentView(scroll);
        File[] files = new File(getFilesDir(), "documents").listFiles(File::isFile);
        if (files == null) return;
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File file : files) {
            Button row = new Button(this);
            row.setAllCaps(false);
            row.setText(file.getName());
            row.setOnClickListener(v -> {
                Uri uri = new Uri.Builder().scheme("content").authority(getPackageName()+".fixtures").appendPath(file.getName()).build();
                setResult(RESULT_OK, new Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                finish();
            });
            list.addView(row);
        }
        if (list.getChildCount() > 0) list.getChildAt(0).requestFocus();
    }
}
