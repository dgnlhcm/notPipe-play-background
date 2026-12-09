package io.github.gohoski.notpipe;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import io.github.gohoski.notpipe.data.VideoInfo;
import io.github.gohoski.notpipe.ui.VideoAdapter;

/**
 * Shows one of the local lists: recently watched videos or liked videos.
 * Both lists live on the device only (see {@link LocalLibrary}).
 */
public class LibraryActivity extends Activity {
    public static final String EXTRA_MODE = "MODE";
    public static final String MODE_RECENT = "recent";
    public static final String MODE_LIKED = "liked";

    private boolean recentMode;
    private final List<VideoInfo> videos = new ArrayList<VideoInfo>();
    private VideoAdapter adapter;
    private ListView listView;
    private TextView emptyView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_library);

        recentMode = !MODE_LIKED.equals(getIntent().getStringExtra(EXTRA_MODE));
        setTitle(recentMode ? R.string.lib_recent : R.string.lib_liked);

        listView = (ListView) findViewById(R.id.library_list);
        emptyView = (TextView) findViewById(R.id.library_empty);
        emptyView.setText(recentMode ? R.string.lib_empty_recent : R.string.lib_empty_liked);

        adapter = new VideoAdapter(this, R.layout.item_video, videos);
        listView.setAdapter(adapter);
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= videos.size()) return;
                Intent intent = new Intent(LibraryActivity.this, VideoActivity.class);
                intent.putExtra("ID", videos.get(position).id);
                startActivity(intent);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Reload every time: a video may have been un-liked or watched since this screen was last shown
        reload();
    }

    private void reload() {
        videos.clear();
        videos.addAll(recentMode ? LocalLibrary.getRecent() : LocalLibrary.getLiked());
        adapter.notifyDataSetChanged();
        boolean empty = videos.isEmpty();
        emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
        listView.setVisibility(empty ? View.GONE : View.VISIBLE);
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.menu_library, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == R.id.menu_library_clear) {
            if (videos.isEmpty()) return true;
            new AlertDialog.Builder(this)
                    .setMessage(recentMode ? R.string.lib_clear_recent_confirm : R.string.lib_clear_liked_confirm)
                    .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            if (recentMode) {
                                LocalLibrary.clearRecent();
                            } else {
                                LocalLibrary.clearLiked();
                            }
                            reload();
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }
}
