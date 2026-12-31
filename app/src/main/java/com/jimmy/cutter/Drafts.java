package com.jimmy.cutter;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import java.util.Map;

/** 草稿存放處：每支影片一份，以 Uri 為鍵，只保留最近幾份。 */
final class Drafts {
    private static final int MAX = 10;

    private Drafts() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("drafts", Context.MODE_PRIVATE);
    }

    static synchronized void save(Context c, Draft d) {
        SharedPreferences p = prefs(c);
        SharedPreferences.Editor e = p.edit().putString(d.uri, d.encode());
        if (!p.contains(d.uri) && p.getAll().size() >= MAX) {
            String oldest = null;
            long time = Long.MAX_VALUE;
            for (Map.Entry<String, ?> x : p.getAll().entrySet()) {
                Draft o = Draft.decode(String.valueOf(x.getValue()));
                long t = o == null ? Long.MIN_VALUE : o.savedAt;
                if (oldest == null || t < time) { oldest = x.getKey(); time = t; }
            }
            e.remove(oldest);
        }
        e.apply();
    }

    static Draft get(Context c, Uri uri) { return Draft.decode(raw(c, uri)); }

    /** 草稿原文，用來判斷匯出期間有沒有再修改過。 */
    static String raw(Context c, Uri uri) { return prefs(c).getString(uri.toString(), null); }

    static synchronized void remove(Context c, Uri uri) { prefs(c).edit().remove(uri.toString()).apply(); }

    /** 不再於開啟 app 時詢問，但之後選同一支影片仍可還原。 */
    static synchronized void stopOffering(Context c, Uri uri) {
        Draft d = get(c, uri);
        if (d == null) return;
        d.offer = false;
        prefs(c).edit().putString(d.uri, d.encode()).apply();
    }

    /** 匯出成功後呼叫；匯出期間若又改過內容，就當作還沒完成。 */
    static synchronized void exported(Context c, Uri uri, String snapshot) {
        if (snapshot != null && snapshot.equals(raw(c, uri))) stopOffering(c, uri);
    }

    /** 最近一份還沒處理完的草稿，沒有則為 null。 */
    static Draft latest(Context c) {
        Draft best = null;
        for (Object v : prefs(c).getAll().values()) {
            Draft d = Draft.decode(String.valueOf(v));
            if (d != null && d.offer && (best == null || d.savedAt > best.savedAt)) best = d;
        }
        return best;
    }
}
