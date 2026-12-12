package io.github.gohoski.notpipe;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import cc.nnproject.json.JSON;
import cc.nnproject.json.JSONArray;
import cc.nnproject.json.JSONObject;
import io.github.gohoski.notpipe.data.ChannelInfo;
import io.github.gohoski.notpipe.data.VideoInfo;

/**
 * Local-only library: subscribed channels, liked videos and recently watched videos.
 * Everything is stored in SharedPreferences on the device; nothing is sent to any server,
 * so no account is needed. The data is lost only if the app is uninstalled or its data is cleared.
 */
public class LocalLibrary {
    private static final String PREFS_NAME = "notPipe_library";
    private static final String KEY_SUBS = "subs";
    private static final String KEY_LIKED = "liked";
    private static final String KEY_RECENT = "recent";
    private static final String KEY_AUDIO_ONLY = "audio_only";

    public static final int MAX_RECENT = 100;
    public static final int MAX_LIKED = 500;

    private static List<ChannelInfo> subscriptions;
    private static List<VideoInfo> liked;
    private static List<VideoInfo> recent;
    private static Boolean audioOnly;

    // Bumped on every change to the subscribed channels so the home feed knows when to reload
    private static int subscriptionsVersion = 0;

    private static SharedPreferences prefs() {
        return NotPipe.getAppContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------------- subscriptions

    public static synchronized int subscriptionsVersion() {
        return subscriptionsVersion;
    }

    public static synchronized boolean hasSubscriptions() {
        ensureSubscriptions();
        return !subscriptions.isEmpty();
    }

    /** @return a copy of the subscribed channels, in the order they were added */
    public static synchronized List<ChannelInfo> getSubscriptions() {
        ensureSubscriptions();
        return new ArrayList<ChannelInfo>(subscriptions);
    }

    public static synchronized boolean isSubscribed(String channelId) {
        if (channelId == null || channelId.length() == 0) return false;
        ensureSubscriptions();
        return indexOfChannel(channelId) >= 0;
    }

    /**
     * Subscribes to the channel, or unsubscribes if it is already subscribed.
     *
     * @return true if the channel is subscribed after the call
     */
    public static synchronized boolean toggleSubscription(ChannelInfo channel) {
        if (channel == null || channel.id == null || channel.id.length() == 0) return false;
        ensureSubscriptions();
        int index = indexOfChannel(channel.id);
        boolean nowSubscribed;
        if (index >= 0) {
            subscriptions.remove(index);
            nowSubscribed = false;
        } else {
            subscriptions.add(channel);
            nowSubscribed = true;
        }
        subscriptionsVersion++;
        saveSubscriptions();
        return nowSubscribed;
    }

    private static int indexOfChannel(String channelId) {
        for (int i = 0; i < subscriptions.size(); i++) {
            if (channelId.equals(subscriptions.get(i).id)) return i;
        }
        return -1;
    }

    private static void ensureSubscriptions() {
        if (subscriptions != null) return;
        subscriptions = new ArrayList<ChannelInfo>();
        try {
            String raw = prefs().getString(KEY_SUBS, null);
            if (raw == null || raw.length() == 0) return;
            JSONArray array = JSON.getArray(raw);
            for (int i = 0; i < array.size(); i++) {
                JSONObject o = array.getObject(i);
                String id = o.getString("id", "");
                if (id.length() == 0) continue;
                subscriptions.add(new ChannelInfo(id, o.getString("title", ""), o.getString("thumb", "")));
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private static void saveSubscriptions() {
        JSONArray array = new JSONArray();
        for (int i = 0; i < subscriptions.size(); i++) {
            ChannelInfo c = subscriptions.get(i);
            JSONObject o = new JSONObject();
            o.put("id", c.id);
            o.put("title", c.title != null ? c.title : "");
            o.put("thumb", c.thumbnail != null ? c.thumbnail : "");
            array.add(o);
        }
        prefs().edit().putString(KEY_SUBS, array.build()).commit();
    }

    // ---------------------------------------------------------------- liked videos

    public static synchronized boolean isLiked(String videoId) {
        if (videoId == null || videoId.length() == 0) return false;
        ensureLiked();
        return indexOfVideo(liked, videoId) >= 0;
    }

    /** @return a copy of the liked videos, most recently liked first */
    public static synchronized List<VideoInfo> getLiked() {
        ensureLiked();
        return new ArrayList<VideoInfo>(liked);
    }

    /**
     * Likes the video, or removes the like if it is already liked.
     *
     * @return true if the video is liked after the call
     */
    public static synchronized boolean toggleLike(VideoInfo video) {
        if (video == null || video.id == null || video.id.length() == 0) return false;
        ensureLiked();
        int index = indexOfVideo(liked, video.id);
        boolean nowLiked;
        if (index >= 0) {
            liked.remove(index);
            nowLiked = false;
        } else {
            liked.add(0, snapshot(video));
            while (liked.size() > MAX_LIKED) liked.remove(liked.size() - 1);
            nowLiked = true;
        }
        saveVideos(KEY_LIKED, liked);
        return nowLiked;
    }

    public static synchronized void clearLiked() {
        ensureLiked();
        liked.clear();
        saveVideos(KEY_LIKED, liked);
    }

    private static void ensureLiked() {
        if (liked == null) liked = loadVideos(KEY_LIKED);
    }

    // ---------------------------------------------------------------- recent videos

    /** @return a copy of the recently watched videos, newest first */
    public static synchronized List<VideoInfo> getRecent() {
        ensureRecent();
        return new ArrayList<VideoInfo>(recent);
    }

    /** Records that the video was watched; a video watched again moves to the top. */
    public static synchronized void addRecent(VideoInfo video) {
        if (video == null || video.id == null || video.id.length() == 0) return;
        ensureRecent();
        int index = indexOfVideo(recent, video.id);
        if (index >= 0) recent.remove(index);
        recent.add(0, snapshot(video));
        while (recent.size() > MAX_RECENT) recent.remove(recent.size() - 1);
        saveVideos(KEY_RECENT, recent);
    }

    public static synchronized void clearRecent() {
        ensureRecent();
        recent.clear();
        saveVideos(KEY_RECENT, recent);
    }

    private static void ensureRecent() {
        if (recent == null) recent = loadVideos(KEY_RECENT);
    }

    // ---------------------------------------------------------------- audio only mode

    /**
     * "Audio only" quality: every video that is opened starts playing in the background
     * (audio only) instead of playing the video. Stays on until a normal quality is chosen.
     */
    public static synchronized boolean isAudioOnlyMode() {
        if (audioOnly == null) audioOnly = Boolean.valueOf(prefs().getBoolean(KEY_AUDIO_ONLY, false));
        return audioOnly.booleanValue();
    }

    public static synchronized void setAudioOnlyMode(boolean enabled) {
        audioOnly = Boolean.valueOf(enabled);
        prefs().edit().putBoolean(KEY_AUDIO_ONLY, enabled).commit();
    }

    // ---------------------------------------------------------------- shared helpers

    private static int indexOfVideo(List<VideoInfo> list, String videoId) {
        for (int i = 0; i < list.size(); i++) {
            if (videoId.equals(list.get(i).id)) return i;
        }
        return -1;
    }

    /**
     * Copies only the plain VideoInfo fields, so a full Video (with comments and related videos)
     * is not kept in memory.
     */
    private static VideoInfo snapshot(VideoInfo v) {
        return new VideoInfo(v.id, v.title, v.thumbnail, v.channel, v.channelThumbnail,
                v.channelId, v.duration, v.views, v.publishedAt);
    }

    private static List<VideoInfo> loadVideos(String key) {
        List<VideoInfo> result = new ArrayList<VideoInfo>();
        try {
            String raw = prefs().getString(key, null);
            if (raw == null || raw.length() == 0) return result;
            JSONArray array = JSON.getArray(raw);
            for (int i = 0; i < array.size(); i++) {
                JSONObject o = array.getObject(i);
                String id = o.getString("id", "");
                if (id.length() == 0) continue;
                long date = o.getLong("date", 0L);
                result.add(new VideoInfo(id,
                        o.getString("title", ""),
                        o.getString("thumb", ""),
                        o.getString("channel", ""),
                        o.getString("cthumb", ""),
                        o.getString("cid", ""),
                        o.getString("dur", ""),
                        o.getLong("views", -1L),
                        date > 0 ? new Date(date) : null));
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return result;
    }

    private static void saveVideos(String key, List<VideoInfo> list) {
        JSONArray array = new JSONArray();
        for (int i = 0; i < list.size(); i++) {
            VideoInfo v = list.get(i);
            JSONObject o = new JSONObject();
            o.put("id", v.id);
            o.put("title", v.title != null ? v.title : "");
            o.put("thumb", v.thumbnail != null ? v.thumbnail : "");
            o.put("channel", v.channel != null ? v.channel : "");
            o.put("cthumb", v.channelThumbnail != null ? v.channelThumbnail : "");
            o.put("cid", v.channelId != null ? v.channelId : "");
            o.put("dur", v.duration != null ? v.duration : "");
            o.put("views", v.views);
            o.put("date", v.publishedAt != null ? v.publishedAt.getTime() : 0L);
            array.add(o);
        }
        prefs().edit().putString(key, array.build()).commit();
    }
}
