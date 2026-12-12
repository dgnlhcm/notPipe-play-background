package io.github.gohoski.notpipe.api;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import io.github.gohoski.notpipe.NotPipe;

/**
 * Remembers how fast each instance (server) answered, so the app tries the fastest ones first
 * instead of picking a random one every time. The speeds survive app restarts.
 *
 * Each instance keeps a moving average of its response time. An instance that was never measured
 * counts as {@link #UNKNOWN_MS}: it is tried before instances known to be slower than that, but
 * after instances known to be faster. A failure counts as a very slow answer. Once in a while
 * ({@link #EXPLORE_ONE_IN}) the order is left random so that an instance that has recovered, or a
 * new one, gets measured again.
 */
public final class InstanceSpeed {
    private static final String PREFS_NAME = "notPipe_speed";
    private static final String KEY_STATS = "stats";

    /** Assumed response time of an instance that has not been measured yet. */
    static final long UNKNOWN_MS = 3000;
    /** A failed request counts as this slow answer. */
    static final long FAILURE_MS = 20000;
    /** One selection in this many is random, to keep the measurements fresh. */
    static final int EXPLORE_ONE_IN = 8;
    private static final int MAX_ENTRIES = 80;

    private static final Random RANDOM = new Random();
    private static Map<String, Long> averages;

    private InstanceSpeed() {}

    /** Host name identifying an instance, or null if the object has none. */
    static String hostOf(Object instance) {
        try {
            if (instance instanceof Metadata) return ((Metadata) instance).getHost();
            if (instance instanceof VideoStream) return ((VideoStream) instance).getHost();
        } catch (Exception ignored) {}
        return null;
    }

    /** Records a successful answer that took {@code millis} milliseconds. */
    public static void recordSuccess(Object instance, long millis) {
        record(hostOf(instance), millis);
    }

    /** Records that the instance failed (timeout, connection error, bad answer). */
    public static void recordFailure(Object instance) {
        record(hostOf(instance), FAILURE_MS);
    }

    static synchronized void record(String host, long millis) {
        if (host == null || host.length() == 0) return;
        load();
        long sample = Math.max(1, Math.min(millis, FAILURE_MS));
        Long old = averages.get(host);
        long updated = old == null ? sample : (old * 6 + sample * 4) / 10;
        averages.remove(host);       // re-insert last so the map stays ordered by recency
        averages.put(host, updated);
        while (averages.size() > MAX_ENTRIES) {
            averages.remove(averages.keySet().iterator().next());
        }
        save();
    }

    /** Expected response time of the instance in milliseconds. */
    static synchronized long score(Object instance) {
        load();
        String host = hostOf(instance);
        Long avg = host == null ? null : averages.get(host);
        return avg == null ? UNKNOWN_MS : avg;
    }

    /**
     * Sorts the list so the instance expected to be fastest comes first. Instances with the same
     * expected speed end up in random order. Occasionally the list is just shuffled.
     */
    public static <T> void sortByPreference(List<T> list) {
        Collections.shuffle(list, RANDOM);
        if (list.size() < 2 || RANDOM.nextInt(EXPLORE_ONE_IN) == 0) return;
        final Map<Object, Long> scores = new java.util.IdentityHashMap<Object, Long>();
        for (int i = 0; i < list.size(); i++) {
            scores.put(list.get(i), score(list.get(i)));
        }
        Collections.sort(list, new Comparator<T>() {
            @Override
            public int compare(T a, T b) {
                long sa = scores.get(a);
                long sb = scores.get(b);
                return sa < sb ? -1 : (sa > sb ? 1 : 0);
            }
        });
    }

    /** The instance expected to be fastest, or null for an empty list. */
    public static <T> T pick(List<T> list) {
        if (list == null || list.isEmpty()) return null;
        List<T> copy = new ArrayList<T>(list);
        sortByPreference(copy);
        return copy.get(0);
    }

    // ---------------------------------------------------------------- persistence

    private static void load() {
        if (averages != null) return;
        averages = new LinkedHashMap<String, Long>();
        try {
            String raw = prefs().getString(KEY_STATS, null);
            if (raw == null || raw.length() == 0) return;
            String[] lines = raw.split("\n");
            for (int i = 0; i < lines.length; i++) {
                int eq = lines[i].lastIndexOf('=');
                if (eq <= 0) continue;
                try {
                    averages.put(lines[i].substring(0, eq), Long.valueOf(lines[i].substring(eq + 1)));
                } catch (NumberFormatException ignored) {}
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private static void save() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> entry : averages.entrySet()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        prefs().edit().putString(KEY_STATS, sb.toString()).commit();
    }

    private static SharedPreferences prefs() {
        return NotPipe.getAppContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
