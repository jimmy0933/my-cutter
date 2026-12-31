package com.jimmy.cutter;

import java.util.ArrayList;
import java.util.List;

/** 一支影片的剪輯草稿。只有純資料與文字格式，不依賴 Android，方便測試。 */
final class Draft {
    private static final String VERSION = "1";

    String uri = "", name = "";
    /** 影片大小，用來確認還是同一支影片（媒體庫的編號可能被重複使用）。 */
    long sizeBytes;
    long savedAt;
    /** 開啟 app 時是否要詢問接續；已匯出或使用者選「先不要」後為 false。 */
    boolean offer = true;
    long selStart, selEnd, position;
    int editing = -1;
    List<long[]> segments = new ArrayList<>();
    boolean[] audio = new boolean[0];

    String encode() {
        StringBuilder seg = new StringBuilder(), au = new StringBuilder();
        for (long[] s : segments) seg.append(seg.length() > 0 ? "," : "").append(s[0]).append('-').append(s[1]);
        for (boolean b : audio) au.append(b ? '1' : '0');
        return VERSION + "\n" + oneLine(uri) + "\n" + oneLine(name) + "\n" + sizeBytes + "\n" + savedAt + "\n"
                + offer + "\n" + selStart + "\n" + selEnd + "\n" + position + "\n" + editing + "\n" + seg + "\n" + au;
    }

    /** 格式不對或沒有片段時回傳 null。 */
    static Draft decode(String text) {
        if (text == null) return null;
        String[] f = text.split("\n", -1);
        if (f.length != 12 || !VERSION.equals(f[0])) return null;
        try {
            Draft d = new Draft();
            d.uri = f[1];
            d.name = f[2];
            d.sizeBytes = Long.parseLong(f[3]);
            d.savedAt = Long.parseLong(f[4]);
            d.offer = Boolean.parseBoolean(f[5]);
            d.selStart = Long.parseLong(f[6]);
            d.selEnd = Long.parseLong(f[7]);
            d.position = Long.parseLong(f[8]);
            d.editing = Integer.parseInt(f[9]);
            for (String s : f[10].split(",")) {
                String[] p = s.split("-");
                long a = Long.parseLong(p[0]), b = Long.parseLong(p[1]);
                if (b <= a) return null;
                d.segments.add(new long[]{a, b});
            }
            d.audio = new boolean[f[11].length()];
            for (int i = 0; i < d.audio.length; i++) d.audio[i] = f[11].charAt(i) == '1';
            return d;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String oneLine(String s) { return s == null ? "" : s.replace('\n', ' ').replace('\r', ' '); }
}
