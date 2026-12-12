package io.github.gohoski.notpipe;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import io.github.gohoski.notpipe.data.ChannelInfo;
import io.github.gohoski.notpipe.data.VideoInfo;
import io.github.gohoski.notpipe.ui.VideoAdapter;
import io.github.gohoski.notpipe.util.ChannelIconResolver;

/**
 * Shows one of the local lists: recently watched videos, liked videos or subscribed channels.
 * All three live on the device only (see {@link LocalLibrary}).
 */
public class LibraryActivity extends Activity {
    public static final String EXTRA_MODE = "MODE";
    public static final String MODE_RECENT = "recent";
    public static final String MODE_LIKED = "liked";
    public static final String MODE_SUBS = "subs";

    private String mode;
    private final List<VideoInfo> videos = new ArrayList<VideoInfo>();
    private final List<ChannelInfo> channels = new ArrayList<ChannelInfo>();
    private VideoAdapter videoAdapter;
    private ChannelAdapter channelAdapter;
    private ListView listView;
    private TextView emptyView;

    private boolean isSubsMode() {
        return MODE_SUBS.equals(mode);
    }

    private boolean isLikedMode() {
        return MODE_LIKED.equals(mode);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_library);

        mode = getIntent().getStringExtra(EXTRA_MODE);
        if (mode == null) mode = MODE_RECENT;

        listView = (ListView) findViewById(R.id.library_list);
        emptyView = (TextView) findViewById(R.id.library_empty);

        if (isSubsMode()) {
            setTitle(R.string.lib_subscribed);
            emptyView.setText(R.string.lib_empty_subs);
            channelAdapter = new ChannelAdapter();
            listView.setAdapter(channelAdapter);
            listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override
                public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    if (position < 0 || position >= channels.size()) return;
                    Intent intent = new Intent(LibraryActivity.this, ChannelActivity.class);
                    intent.putExtra("ID", channels.get(position).id);
                    startActivity(intent);
                }
            });
            listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
                @Override
                public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                    if (position < 0 || position >= channels.size()) return false;
                    confirmUnsubscribe(channels.get(position));
                    return true;
                }
            });
        } else {
            setTitle(isLikedMode() ? R.string.lib_liked : R.string.lib_recent);
            emptyView.setText(isLikedMode() ? R.string.lib_empty_liked : R.string.lib_empty_recent);
            videoAdapter = new VideoAdapter(this, R.layout.item_video, videos);
            listView.setAdapter(videoAdapter);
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
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Reload every time: a video may have been un-liked or watched, or a channel unsubscribed, since last shown
        reload();
    }

    private void reload() {
        boolean empty;
        if (isSubsMode()) {
            channels.clear();
            channels.addAll(LocalLibrary.getSubscriptions());
            // A-Z by name; Collator handles accented letters in the user's language
            final Collator collator = Collator.getInstance();
            Collections.sort(channels, new Comparator<ChannelInfo>() {
                @Override
                public int compare(ChannelInfo a, ChannelInfo b) {
                    return collator.compare(displayName(a), displayName(b));
                }
            });
            channelAdapter.notifyDataSetChanged();
            empty = channels.isEmpty();
        } else {
            videos.clear();
            videos.addAll(isLikedMode() ? LocalLibrary.getLiked() : LocalLibrary.getRecent());
            videoAdapter.notifyDataSetChanged();
            empty = videos.isEmpty();
        }
        emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
        listView.setVisibility(empty ? View.GONE : View.VISIBLE);
    }

    private static String displayName(ChannelInfo c) {
        return c.title != null && c.title.length() > 0 ? c.title : c.id;
    }

    private void confirmUnsubscribe(final ChannelInfo channel) {
        new AlertDialog.Builder(this)
                .setMessage(getString(R.string.lib_unsubscribe_confirm, displayName(channel)))
                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        // toggleSubscription removes a channel that is already subscribed
                        LocalLibrary.toggleSubscription(channel);
                        reload();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        // Subscribed channels are removed one by one (long press); "Clear all" is for the video lists
        if (!isSubsMode()) {
            getMenuInflater().inflate(R.menu.menu_library, menu);
        }
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == R.id.menu_library_clear) {
            if (videos.isEmpty()) return true;
            final boolean liked = isLikedMode();
            new AlertDialog.Builder(this)
                    .setMessage(liked ? R.string.lib_clear_liked_confirm : R.string.lib_clear_recent_confirm)
                    .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            if (liked) {
                                LocalLibrary.clearLiked();
                            } else {
                                LocalLibrary.clearRecent();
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

    /** One row per subscribed channel: icon and name. */
    private class ChannelAdapter extends ArrayAdapter<ChannelInfo> {
        ChannelAdapter() {
            super(LibraryActivity.this, R.layout.item_channel_row, channels);
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) {
                row = LayoutInflater.from(getContext()).inflate(R.layout.item_channel_row, parent, false);
            }
            ChannelInfo channel = getItem(position);
            ((TextView) row.findViewById(R.id.channel_row_title)).setText(displayName(channel));
            ImageView icon = (ImageView) row.findViewById(R.id.channel_row_icon);
            icon.setImageDrawable(null);
            ChannelIconResolver.loadInto(icon, channel.id, channel.thumbnail, new ChannelIconResolver.OnIconResolvedListener() {
                @Override
                public void onIconResolved(String channelId, String url) {
                    // The icon was missing and has just been found: redraw the rows
                    notifyDataSetChanged();
                }
            });
            return row;
        }
    }
}
