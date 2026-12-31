package com.jimmy.cutter;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements View.OnClickListener {
    private static final int REQ_PICK = 1;
    private static final int A_PICK = 1, A_PLAY = 2, A_PREV = 3, A_NEXT = 4, A_START = 5,
            A_END = 6, A_ADD = 7, A_EXPORT = 8, A_STEP_BACK = 9, A_STEP_FWD = 10, A_LIBRARY = 11, A_SEGS = 12, A_SETTINGS = 13,
            A_CANCEL = 14, A_BACK_10 = 15, A_BACK_1 = 16, A_FWD_1 = 17, A_FWD_10 = 18,
            A_PREVIEW_SEL = 19, A_PREVIEW_ALL = 20, A_PLAY_OUT = 21, A_SHARE_OUT = 22;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<long[]> segments = new ArrayList<>();

    private Uri uri;
    private VideoInfo info;
    private long selStartUs = 0, selEndUs = 0;
    private boolean seeking;
    /** 目前位置。播放中以播放器為準，暫停時以最後一次定位為準（不受播放器重建影響）。 */
    private long curUs;
    private MediaPlayer mediaPlayer;
    private boolean resumePlay;
    /** 每次載入影片遞增，讓較早的分析結果作廢。 */
    private int loadSeq;
    /** 正在修改的片段索引，-1 = 沒有。 */
    private int editing = -1;
    /** 目前影片分析失敗的原因，null = 沒有失敗。 */
    private String loadError;
    /** 系統重建畫面後要還原的編輯狀態，分析完成後套用。 */
    private Bundle restore;

    private VideoView video;
    private TextView timeLabel, infoLabel, selLabel, status;
    private Button btnPlay, btnExport, btnCancel, btnStart, btnEnd, btnGear, btnAdd, btnAddL, btnSegsL, btnBackL, btnFwdL, btnPreviewSel, btnPreviewAll;
    private LinearLayout resultRow;
    private android.widget.ImageButton btnPrevL, btnNextL;
    private LinearLayout landBar;
    private Dialog segDialog;
    private LinearLayout segList;
    private LinearLayout audioBox;
    private final List<CheckBox> audioChecks = new ArrayList<>();

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (video != null && info != null && !seeking) {
                int pos = (int) (posUs() / 1000);
                timeline.setPositionMs(pos);
                updateTime(pos);
            }
            if (video != null) showPlaying(video.isPlaying() || preview != null);
            ui.postDelayed(this, 150);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        AppLog.init(this);
        CrashReporter.install(this);
        AppLog.i("APP", "啟動\n" + AppLog.header(this));
        try {
            buildUi();
        } catch (Throwable t) {
            CrashReporter.save(this, t);
            throw new RuntimeException(t);
        }
        refreshSegments();
        String last = CrashReporter.consume(this);
        if (last != null) status.setText("上次閃退原因（請截圖回報）：\n" + last);
        ExportService.cleanLeftovers(this);
        if (b != null && b.getParcelable("uri") != null) {
            Uri u = b.getParcelable("uri");
            load(u);
            restore = b;
        } else if (b != null || !openShared(getIntent())) {
            offerLatestDraft();
        }
    }

    // ---------------------------------------------------------------- 草稿

    /** 有片段時存成草稿；片段全刪掉就不留。每次編輯都會呼叫，所以 app 隨時被關掉都不會遺失。 */
    private void saveDraft() {
        if (info == null || uri == null) return;
        if (segments.isEmpty()) { Drafts.remove(this, uri); return; }
        Draft d = new Draft();
        d.uri = uri.toString();
        d.name = info.displayName;
        d.sizeBytes = info.sizeBytes;
        d.savedAt = System.currentTimeMillis();
        d.selStart = selStartUs;
        d.selEnd = selEndUs;
        d.position = curUs;
        d.editing = editing;
        d.segments = segments;
        d.audio = audioState();
        Drafts.save(this, d);
    }

    private boolean[] audioState() {
        boolean[] a = new boolean[audioChecks.size()];
        for (int i = 0; i < a.length; i++) a[i] = audioChecks.get(i).isChecked();
        return a;
    }

    private static Bundle toBundle(Draft d) {
        long[] flat = new long[d.segments.size() * 2];
        for (int i = 0; i < d.segments.size(); i++) {
            flat[2 * i] = d.segments.get(i)[0];
            flat[2 * i + 1] = d.segments.get(i)[1];
        }
        Bundle b = new Bundle();
        b.putLongArray("segments", flat);
        b.putLongArray("position", new long[]{d.selStart, d.selEnd, d.position});
        b.putBooleanArray("audio", d.audio);
        b.putInt("editing", d.editing);
        b.putLong("size", d.sizeBytes);
        return b;
    }

    private static String describe(Draft d) {
        return d.name + "\n" + d.segments.size() + " 個片段，"
                + new java.text.SimpleDateFormat("M/d HH:mm", Locale.US).format(new java.util.Date(d.savedAt)) + " 儲存";
    }

    private android.app.AlertDialog.Builder alert(String title, String message) {
        return new android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(title).setMessage(message);
    }

    /** 開啟 app 時，詢問是否接續上次沒匯出的剪輯。 */
    private void offerLatestDraft() {
        final Draft d = Drafts.latest(this);
        if (d == null) return;
        final Uri u = Uri.parse(d.uri);
        try (android.os.ParcelFileDescriptor f = getContentResolver().openFileDescriptor(u, "r")) {
            if (f == null) return;
        } catch (Exception e) { // 影片已刪除，或沒有讀取權限
            AppLog.i("DRAFT", "草稿的影片無法開啟 " + u + " " + e);
            return;
        }
        alert("繼續上次的剪輯？", describe(d))
                .setPositiveButton("繼續", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface x, int which) {
                        load(u);
                        restore = toBundle(d);
                    }
                })
                .setNegativeButton("先不要", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface x, int which) {
                        Drafts.stopOffering(MainActivity.this, u);
                        toast("草稿仍保留，再選這支影片即可還原");
                    }
                })
                .show();
    }

    /** 選到有草稿的影片時，詢問要還原還是重新開始。 */
    private void offerDraftFor(final Uri u, final int seq) {
        final Draft d = Drafts.get(this, u);
        if (d == null) return;
        if (d.sizeBytes != info.sizeBytes) { // 同一個編號已經是別的影片
            Drafts.remove(this, u);
            return;
        }
        alert("這支影片有草稿", describe(d))
                .setPositiveButton("還原", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface x, int which) {
                        if (seq != loadSeq) return;
                        restore = toBundle(d);
                        applyRestore();
                    }
                })
                .setNegativeButton("重新開始", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface x, int which) {
                        Drafts.remove(MainActivity.this, u);
                    }
                })
                .setCancelable(false)
                .show();
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        openShared(i);
    }

    /** 從其他 app「分享」或「開啟方式」帶進來的影片；回傳是否有帶影片。 */
    private boolean openShared(Intent i) {
        if (i == null) return false;
        Uri u = null;
        if (Intent.ACTION_SEND.equals(i.getAction())) u = i.getParcelableExtra(Intent.EXTRA_STREAM);
        else if (Intent.ACTION_VIEW.equals(i.getAction())) u = i.getData();
        if (u == null) return false;
        AppLog.i("LOAD", "由其他 app 開啟 " + u);
        if ("content".equals(u.getScheme())) requestLoad(u);
        else toast("無法開啟這種來源的影片");
        return true;
    }

    @Override protected void onSaveInstanceState(Bundle o) {
        super.onSaveInstanceState(o);
        if (uri == null) return;
        if (info == null) { // 還在分析：沿用尚未套用的還原資料
            if (restore != null) {
                o.putLongArray("segments", restore.getLongArray("segments"));
                o.putLongArray("position", restore.getLongArray("position"));
                o.putBooleanArray("audio", restore.getBooleanArray("audio"));
                o.putInt("editing", restore.getInt("editing", -1));
                o.putLong("size", restore.getLong("size", 0));
            }
            o.putParcelable("uri", uri);
            return;
        }
        long[] flat = new long[segments.size() * 2];
        for (int i = 0; i < segments.size(); i++) {
            flat[2 * i] = segments.get(i)[0];
            flat[2 * i + 1] = segments.get(i)[1];
        }
        o.putParcelable("uri", uri);
        o.putLongArray("segments", flat);
        o.putLongArray("position", new long[]{selStartUs, selEndUs, curUs});
        o.putBooleanArray("audio", audioState());
        o.putInt("editing", editing);
    }

    private void applyRestore() {
        Bundle b = restore;
        restore = null;
        if (b == null) return;
        long size = b.getLong("size", 0);
        if (size > 0 && size != info.sizeBytes) {
            toast("影片內容已變更，無法還原草稿");
            Drafts.remove(this, uri);
            return;
        }
        long[] flat = b.getLongArray("segments"), pos = b.getLongArray("position");
        boolean[] audio = b.getBooleanArray("audio");
        if (flat != null) {
            for (int i = 0; i + 1 < flat.length; i += 2) segments.add(new long[]{flat[i], flat[i + 1]});
        }
        int e = b.getInt("editing", -1);
        editing = e < segments.size() ? e : -1;
        if (pos != null) {
            selStartUs = pos[0];
            selEndUs = pos[1];
            seekTo(pos[2]);
        }
        if (audio != null && audio.length == audioChecks.size()) {
            for (int i = 0; i < audio.length; i++) {
                if (audioChecks.get(i).isEnabled()) audioChecks.get(i).setChecked(audio[i]);
            }
        }
        refreshSegments();
    }

    @Override protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ---------------------------------------------------------------- UI

    private static final int BG = 0xFF0F1115, CARD = 0xFF1A1D23, ACCENT = 0xFFFF7043,
            TEXT = 0xFFE8EAED, MUTED = 0xFF9AA0A6, TONAL = 0xFF2A2E36, GREEN = 0xFF42D392;

    private ProgressBar progress;
    private TimelineView timeline;
    private TextView emptyHint;

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    private Drawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), g, null);
    }

    private TextView text(String t, int sp, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(sp);
        v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        return v;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setColor(CARD);
        g.setCornerRadius(dp(16));
        c.setBackground(g);
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        return c;
    }

    /** style: 0 = 主要（橘色實心）, 1 = 次要（深灰）, 2 = 危險/文字 */
    private Button button(String label, int action, int style) {
        Button bt = new Button(this);
        bt.setText(label);
        bt.setAllCaps(false);
        bt.setTextSize(14);
        bt.setTypeface(Typeface.DEFAULT_BOLD);
        bt.setTextColor(style == 0 ? 0xFF1A1208 : style == 1 ? TEXT : 0xFFFF8A80);
        bt.setBackground(round(style == 0 ? ACCENT : TONAL, 12));
        bt.setMinHeight(0);
        bt.setMinimumHeight(0);
        bt.setMinWidth(0);
        bt.setMinimumWidth(0);
        bt.setPadding(dp(10), dp(10), dp(10), dp(10));
        bt.setStateListAnimator(null);
        bt.setId(action);
        bt.setOnClickListener(this);
        return bt;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    /** 純圖示按鈕（無文字）。 */
    private android.widget.ImageButton iconButton(int res, int action, String description) {
        android.widget.ImageButton b = new android.widget.ImageButton(this);
        b.setImageResource(res);
        b.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        b.setBackground(round(TONAL, 12));
        b.setPadding(dp(4), dp(8), dp(4), dp(8));
        b.setStateListAnimator(null);
        b.setContentDescription(description);
        b.setId(action);
        b.setOnClickListener(this);
        return b;
    }

    private void addWeighted(LinearLayout r, View v, float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, weight);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        r.addView(v, lp);
    }

    private void addGap(LinearLayout r) {
        r.addView(new View(this), new LinearLayout.LayoutParams(dp(14), 1));
    }

    private void addWeighted(LinearLayout r, View v) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        r.addView(v, lp);
    }

    @Override public void onClick(View v) {
        switch (v.getId()) {
            case A_LIBRARY: startActivityForResult(new Intent(this, VideoPickerActivity.class), REQ_PICK); break;
            case A_PLAY: togglePlay(); break;
            case A_PREV: jumpKeyframe(false); break;
            case A_NEXT: jumpKeyframe(true); break;
            case A_STEP_BACK: stepFrame(false); break;
            case A_STEP_FWD: stepFrame(true); break;
            case A_BACK_10: skip(-10_000_000L); break;
            case A_BACK_1: skip(-1_000_000L); break;
            case A_FWD_1: skip(1_000_000L); break;
            case A_FWD_10: skip(10_000_000L); break;
            case A_PREVIEW_SEL: previewSelection(); break;
            case A_PREVIEW_ALL: previewAll(); break;
            case A_PLAY_OUT: openResult(false); break;
            case A_SHARE_OUT: openResult(true); break;
            case A_CANCEL: ExportService.cancel(); status.setText("取消中…"); break;
            case A_START: setStart(); break;
            case A_END: setEnd(); break;
            case A_ADD: addSegment(); break;
            case A_EXPORT: export(); break;
            case A_SEGS: showSegDialog(); break;
            case A_SETTINGS: showSettings(); break;
            default: break;
        }
    }

    private void buildUi() {
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        headerRow = row();
        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.addView(text("無損剪輯", 24, TEXT, true));
        String ver = "";
        try { ver = " v" + getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) { }
        titleCol.addView(text("不重新編碼 · 畫質不變 · 檔案更小" + ver, 12, MUTED, false));
        headerRow.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1f));
        btnGear = button("⚙ 設定", A_SETTINGS, 1);

        // 選擇來源
        pickCard = card();
        pickCard.addView(text("選擇影片", 13, MUTED, false));
        LinearLayout pickRow = row();
        pickRow.setPadding(0, dp(8), 0, 0);
        addWeighted(pickRow, button("相簿", A_LIBRARY, 0));
        pickCard.addView(pickRow);
        infoLabel = text("尚未選擇影片", 12, MUTED, false);
        infoLabel.setPadding(0, dp(10), 0, 0);
        pickCard.addView(infoLabel);

        // 預覽 + 時間軸
        player = card();
        player.setPadding(dp(8), dp(8), dp(8), dp(8));
        frame = new FrameLayout(this);
        GradientDrawable fg = new GradientDrawable();
        fg.setColor(0xFF000000);
        fg.setCornerRadius(dp(12));
        frame.setBackground(fg);
        video = new VideoView(this);
        video.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer mp) {
                mediaPlayer = mp;
                emptyHint.setVisibility(View.GONE);
                // 切到背景或旋轉後播放器會重建，回到原本的位置
                ui.post(new Runnable() {
                    @Override public void run() {
                        stopPreview();
                        seekTo(curUs);
                        if (resumePlay) video.start();
                        resumePlay = false;
                    }
                });
            }
        });
        video.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer mp) {
                if (info != null) curUs = info.lastFrameUs;
                if (preview == null) return;
                long[] s = preview.get(previewIdx);
                long played = android.os.SystemClock.uptimeMillis() - previewSeekAt;
                // 才剛跳到這一段就收到「播完」，是上一段晚到的通知；片尾的極短片段則是真的播完了
                if (previewSeeking && played < (s[1] - s[0]) / 1000) video.start();
                else nextPreview();
            }
        });
        video.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                AppLog.i("PLAY", "預覽失敗 what=" + what + " extra=" + extra);
                mediaPlayer = null;
                stopPreview();
                emptyHint.setText("這支影片無法預覽，仍可用時間軸剪輯");
                emptyHint.setVisibility(View.VISIBLE);
                return true;
            }
        });
        frame.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        emptyHint = text("預覽區", 14, MUTED, false);
        frame.addView(emptyHint, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        player.addView(frame, new LinearLayout.LayoutParams(-1, dp(220)));

        timeline = new TimelineView(this);
        timeline.setOnSeek(new TimelineView.OnSeek() {
            @Override public void onSeek(int ms, boolean finished) {
                stopPreview();
                seeking = !finished;
                seekTo(ms * 1000L);
            }
        });
        player.addView(timeline, new LinearLayout.LayoutParams(-1, -2));

        timeLabel = text("00:00.000 / 00:00.000", 16, TEXT, true);
        timeLabel.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        timeLabel.setGravity(Gravity.CENTER);
        player.addView(timeLabel);

        ctrlRow = row();
        btnPlay = button("▶ 播放", A_PLAY, 0);
        btnPlay.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { previewSelection(); return true; }
        });
        btnStart = button("[ 設為起點", A_START, 1);
        btnEnd = button("設為終點 ]", A_END, 1);

        // 橫向專用：把所有操作併成一排
        landBar = row();
        btnPrevL = iconButton(R.drawable.ic_key_prev, A_PREV, "上一個關鍵幀");
        btnNextL = iconButton(R.drawable.ic_key_next, A_NEXT, "下一個關鍵幀");
        btnBackL = button("−1", A_STEP_BACK, 1);
        btnBackL.setContentDescription("前一幀");
        btnFwdL = button("+1", A_STEP_FWD, 1);
        btnFwdL.setContentDescription("後一幀");
        // 橫向放不下秒數按鈕，改成長按 −1／+1 跳 1 秒
        btnBackL.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { skip(-1_000_000L); return true; }
        });
        btnFwdL.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { skip(1_000_000L); return true; }
        });
        btnAddL = button("＋ 片段", A_ADD, 0);
        btnSegsL = button("片段/匯出", A_SEGS, 1);

        pickBar = row();
        addWeighted(pickBar, button("相簿", A_LIBRARY, 0));

        // 選取
        LinearLayout sel = selCard = card();
        sel.addView(text("剪輯範圍", 13, MUTED, false));
        selLabel = text("—", 18, TEXT, true);
        selLabel.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        selLabel.setPadding(0, dp(4), 0, dp(8));
        sel.addView(selLabel);
        LinearLayout r2 = row();
        addWeighted(r2, button("◀ 上個關鍵幀", A_PREV, 1));
        addWeighted(r2, button("下個關鍵幀 ▶", A_NEXT, 1));
        sel.addView(r2);
        LinearLayout r2b = row();
        r2b.setPadding(0, dp(8), 0, 0);
        addWeighted(r2b, button("−1 幀", A_STEP_BACK, 1));
        addWeighted(r2b, button("+1 幀", A_STEP_FWD, 1));
        sel.addView(r2b);
        LinearLayout r2c = row();
        r2c.setPadding(0, dp(8), 0, 0);
        addWeighted(r2c, button("−10 秒", A_BACK_10, 1));
        addWeighted(r2c, button("−1 秒", A_BACK_1, 1));
        addWeighted(r2c, button("+1 秒", A_FWD_1, 1));
        addWeighted(r2c, button("+10 秒", A_FWD_10, 1));
        sel.addView(r2c);
        LinearLayout r3 = row();
        r3.setPadding(0, dp(8), 0, 0);
        btnAdd = button("＋ 加入片段", A_ADD, 0);
        btnPreviewSel = button("試播範圍", A_PREVIEW_SEL, 1);
        addWeighted(r3, btnPreviewSel);
        addWeighted(r3, btnAdd);
        sel.addView(r3);
        sel.addView(text("起點自動對齊關鍵幀；終點可在任意幀，包含畫面上這一幀。\n時間軸可用雙指放大、左右平移；長按「播放」也能試播範圍。", 11, MUTED, false));

        // 片段列表
        segCard = card();
        segCard.addView(text("保留的片段（依序合併）", 13, MUTED, false));
        segList = new LinearLayout(this);
        segList.setOrientation(LinearLayout.VERTICAL);
        segCard.addView(segList);
        btnPreviewAll = button("▶ 依序試播全部", A_PREVIEW_ALL, 1);
        LinearLayout.LayoutParams pa = new LinearLayout.LayoutParams(-1, -2);
        pa.topMargin = dp(12);
        segCard.addView(btnPreviewAll, pa);

        // 匯出
        LinearLayout out = outCard = card();
        out.addView(text("音軌（勾選要保留的；未勾選的會移除以瘦身）", 13, MUTED, false));
        audioBox = new LinearLayout(this);
        audioBox.setOrientation(LinearLayout.VERTICAL);
        out.addView(audioBox);
        showAudioTracks(null);
        btnExport = button("無損匯出", A_EXPORT, 0);
        btnExport.setTextSize(16);
        btnExport.setEnabled(false);
        btnExport.setAlpha(0.4f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        out.addView(btnExport, lp);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progress.setVisibility(View.GONE);
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-1, dp(6));
        pl.topMargin = dp(10);
        out.addView(progress, pl);
        btnCancel = button("取消匯出", A_CANCEL, 2);
        btnCancel.setVisibility(View.GONE);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(-1, -2);
        cl.topMargin = dp(10);
        out.addView(btnCancel, cl);
        status = text("", 13, TEXT, false);
        status.setPadding(0, dp(8), 0, 0);
        out.addView(status);
        resultRow = row();
        resultRow.setPadding(0, dp(8), 0, 0);
        addWeighted(resultRow, button("▶ 播放成品", A_PLAY_OUT, 1));
        addWeighted(resultRow, button("分享成品", A_SHARE_OUT, 1));
        resultRow.setVisibility(View.GONE);
        out.addView(resultRow);

        applyLayout();
    }

    private LinearLayout headerRow, pickCard, player, selCard, segCard, outCard, pickBar, ctrlRow;
    private FrameLayout frame;

    private void detach(View v) {
        ViewGroup p = (ViewGroup) v.getParent();
        if (p != null) p.removeView(v);
    }

    private LinearLayout.LayoutParams cardParams(int w, int h, float weight, int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h, weight);
        lp.topMargin = dp(topMarginDp);
        return lp;
    }

    private void compact(Button b, boolean land) {
        b.setTextSize(land ? 12 : 14);
        int h = land ? dp(4) : dp(10), v = land ? dp(8) : dp(10);
        b.setPadding(h, v, h, v);
    }

    private void overlayStyle(TextView t, int sp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(0x99000000);
        g.setCornerRadius(dp(8));
        t.setBackground(g);
        t.setTextSize(sp);
        t.setPadding(dp(8), dp(2), dp(8), dp(2));
    }

    /**
     * 直向：單欄捲動。
     * 橫向：沒有側欄，頂端一排選影片＋設定，預覽盡量鋪滿，所有操作併成預覽下方一排；片段/匯出改用彈出視窗。
     */
    private void applyLayout() {
        boolean land = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        // 重排版面會讓 VideoView 重建 surface，先記下播放狀態再還原
        posUs();
        stopPreview();
        if (video.isPlaying()) resumePlay = true;
        if (segDialog != null && segDialog.isShowing()) segDialog.dismiss();

        View[] all = {headerRow, pickCard, player, selCard, segCard, outCard, pickBar, timeLabel, infoLabel,
                selLabel, btnGear, btnStart, btnPlay, btnEnd, btnPrevL, btnNextL, btnBackL, btnFwdL, btnAddL, btnSegsL, ctrlRow, landBar};
        for (View v : all) detach(v);
        ctrlRow.removeAllViews();
        landBar.removeAllViews();
        timeline.setCompact(land);
        applyImmersive(land);

        Button[] bs = {btnStart, btnPlay, btnEnd, btnBackL, btnFwdL, btnAddL, btnSegsL, btnGear};
        for (Button b : bs) compact(b, land);
        for (int i = 0; i < pickBar.getChildCount(); i++) compact((Button) pickBar.getChildAt(i), land);

        if (land) {
            // 時間與選取範圍疊在預覽上
            overlayStyle(timeLabel, 13);
            frame.addView(timeLabel, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
            overlayStyle(selLabel, 12);
            selLabel.setTextSize(12);
            FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
            sl.leftMargin = dp(6);
            sl.topMargin = dp(6);
            frame.addView(selLabel, sl);

            // 三組：①看畫面（上一關鍵幀／−1 幀／播放／+1 幀／下一關鍵幀）②標記（起點／終點／加入）③管理（片段/匯出）
            btnStart.setText("[ 起點");
            btnEnd.setText("終點 ]");
            addWeighted(landBar, btnPrevL, 0.7f);
            addWeighted(landBar, btnBackL, 0.6f);
            addWeighted(landBar, btnPlay, 1.4f);
            addWeighted(landBar, btnFwdL, 0.6f);
            addWeighted(landBar, btnNextL, 0.7f);
            addGap(landBar);
            addWeighted(landBar, btnStart, 1f);
            addWeighted(landBar, btnEnd, 1f);
            addWeighted(landBar, btnAddL, 1.2f);
            addGap(landBar);
            addWeighted(landBar, btnSegsL, 1.4f);
            landBar.setPadding(0, dp(4), 0, 0);
            player.addView(landBar, new LinearLayout.LayoutParams(-1, -2));

            frame.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1f));
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(BG);
            root.setPadding(dp(22), dp(4), dp(22), dp(4));
            LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(-2, -2);
            gp.leftMargin = dp(6);
            pickBar.addView(btnGear, gp);
            root.addView(pickBar, new LinearLayout.LayoutParams(-1, -2));
            player.setPadding(dp(6), dp(6), dp(6), dp(6));
            root.addView(player, cardParams(-1, 0, 1f, 4));
            setContentView(root);
        } else {
            timeLabel.setBackground(null);
            timeLabel.setTextSize(16);
            timeLabel.setPadding(0, 0, 0, 0);
            player.addView(timeLabel, new LinearLayout.LayoutParams(-1, -2));

            btnStart.setText("[ 設為起點");
            btnEnd.setText("設為終點 ]");
            addWeighted(ctrlRow, btnStart);
            addWeighted(ctrlRow, btnPlay);
            addWeighted(ctrlRow, btnEnd);
            ctrlRow.setPadding(0, dp(10), 0, 0);
            player.addView(ctrlRow, new LinearLayout.LayoutParams(-1, -2));

            selLabel.setBackground(null);
            selLabel.setTextSize(18);
            selLabel.setPadding(0, dp(4), 0, dp(8));
            selCard.addView(selLabel, 1);

            frame.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(220)));
            player.setPadding(dp(8), dp(8), dp(8), dp(8));
            infoLabel.setPadding(0, dp(10), 0, 0);
            pickCard.addView(infoLabel);
            headerRow.addView(btnGear, new LinearLayout.LayoutParams(-2, -2));

            ScrollView scroll = new ScrollView(this);
            scroll.setBackgroundColor(BG);
            scroll.setFillViewport(true);
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(dp(14), dp(16), dp(14), dp(28));
            scroll.addView(root);
            root.addView(headerRow, new LinearLayout.LayoutParams(-1, -2));
            root.addView(pickCard, cardParams(-1, -2, 0f, 12));
            root.addView(player, cardParams(-1, -2, 0f, 12));
            root.addView(selCard, cardParams(-1, -2, 0f, 12));
            root.addView(segCard, cardParams(-1, -2, 0f, 12));
            root.addView(outCard, cardParams(-1, -2, 0f, 12));
            setContentView(scroll);
        }
        applyImmersive(land);
    }

    // ---------------------------------------------------------------- dialogs

    private Dialog fullDialog(String title, View content) {
        final Dialog d = new Dialog(this, android.R.style.Theme_Material_NoActionBar);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(16), dp(10), dp(16), dp(10));
        LinearLayout top = row();
        top.addView(text(title, 18, TEXT, true), new LinearLayout.LayoutParams(0, -2, 1f));
        Button close = button("關閉", 0, 1);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { d.dismiss(); }
        });
        top.addView(close, new LinearLayout.LayoutParams(-2, -2));
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));
        ScrollView sv = new ScrollView(this);
        sv.addView(content);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));
        d.setContentView(root);
        return d;
    }

    /** 橫向時，片段列表／音軌／匯出放在這個視窗裡。 */
    private void showSegDialog() {
        detach(infoLabel);
        detach(segCard);
        detach(outCard);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        infoLabel.setPadding(0, dp(4), 0, 0);
        col.addView(infoLabel, new LinearLayout.LayoutParams(-1, -2));
        col.addView(segCard, cardParams(-1, -2, 0f, 10));
        col.addView(outCard, cardParams(-1, -2, 0f, 10));
        segDialog = fullDialog("片段與匯出", col);
        segDialog.show();
    }

    private void showSettings() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView head = text(AppLog.header(this), 12, MUTED, false);
        head.setTextIsSelectable(true);
        col.addView(head);

        final TextView log = text(AppLog.readNewestFirst(80000), 10, TEXT, false);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);

        LinearLayout r = row();
        r.setPadding(0, dp(10), 0, dp(6));
        Button copy = button("複製日誌", 0, 0);
        copy.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String all = AppLog.header(MainActivity.this) + "\n\n" + AppLog.read();
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("my-cutter log", all));
                toast("已複製 " + all.length() + " 字元");
            }
        });
        Button clear = button("清除日誌", 0, 1);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                AppLog.clear();
                log.setText("");
                toast("已清除");
            }
        });
        addWeighted(r, copy);
        addWeighted(r, clear);
        col.addView(r);
        col.addView(text("日誌（最新在最上方；複製時為完整、依時間排序）", 11, MUTED, false));
        col.addView(log);
        fullDialog("設定 / 日誌", col).show();
    }

    /** 橫向：隱藏狀態列／導覽列並延伸到鏡頭孔區域，讓預覽盡量大。 */
    private void applyImmersive(boolean land) {
        View d = getWindow().getDecorView();
        if (land) {
            d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        } else {
            d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
        try { // API 28+ 的欄位，編譯用的 android.jar 沒有，改用反射
            android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.getClass().getField("layoutInDisplayCutoutMode")
                    .setInt(lp, land ? (Build.VERSION.SDK_INT >= 30 ? 3 : 1) : 0);
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) { }
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersive(getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE);
        }
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        applyLayout();
    }

    private void showAudioTracks(VideoInfo vi) {
        audioBox.removeAllViews();
        audioChecks.clear();
        if (vi == null || vi.audioTracks.isEmpty()) {
            TextView t = text(vi == null ? "選擇影片後顯示" : "此影片沒有音軌", 12, MUTED, false);
            t.setPadding(0, dp(4), 0, dp(4));
            audioBox.addView(t);
            return;
        }
        for (int i = 0; i < vi.audioTracks.size(); i++) {
            CheckBox cb = new CheckBox(this);
            boolean can = vi.audioSupported.get(i);
            cb.setText("音軌 " + (i + 1) + "：" + vi.audioDesc.get(i)
                    + (can ? "" : "（" + (vi.outWebm ? "WebM" : "MP4") + " 不支援此格式，無法保留）"));
            cb.setEnabled(can);
            cb.setTextColor(can ? TEXT : MUTED);
            cb.setTextSize(13);
            cb.setChecked(can);
            cb.setTag(vi.audioTracks.get(i));
            cb.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { saveDraft(); }
            });
            audioChecks.add(cb);
            audioBox.addView(cb);
        }
    }

    private void setExportEnabled(boolean on) {
        on = on && !ExportService.running && info != null && info.videoSupported;
        btnExport.setEnabled(on);
        btnExport.setAlpha(on ? 1f : 0.4f);
    }

    private void refreshSegments() {
        segList.removeAllViews();
        long sum = 0;
        if (segments.isEmpty()) {
            TextView t = text("還沒有片段，設定起點與終點後按「加入片段」。", 12, MUTED, false);
            t.setPadding(0, dp(8), 0, 0);
            segList.addView(t);
            if (info != null && !ExportService.running) status.setText("");
        }
        for (int i = 0; i < segments.size(); i++) {
            final int idx = i;
            long[] s = segments.get(i);
            sum += s[1] - s[0];
            LinearLayout r = row();
            r.setPadding(0, dp(8), 0, 0);
            TextView badge = text(String.valueOf(i + 1), 12, 0xFF08130E, true);
            badge.setGravity(Gravity.CENTER);
            badge.setBackground(round(GREEN, 12));
            r.addView(badge, new LinearLayout.LayoutParams(dp(24), dp(24)));
            TextView t = text(fmt(s[0]) + " → " + fmt(s[1]) + "  (" + fmt(s[1] - s[0]) + ")", 13, TEXT, false);
            t.setTypeface(Typeface.MONOSPACE);
            t.setPadding(dp(10), 0, 0, 0);
            r.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
            segList.addView(r);
            LinearLayout ops = row();
            ops.setPadding(dp(30), dp(4), 0, 0);
            addSegOp(ops, "↑", OP_UP, idx, idx > 0);
            addSegOp(ops, "↓", OP_DOWN, idx, idx < segments.size() - 1);
            addSegOp(ops, editing == idx ? "取消修改" : "修改", OP_EDIT, idx, true);
            addSegOp(ops, "刪除", OP_DELETE, idx, true);
            segList.addView(ops);
        }
        btnPreviewAll.setVisibility(segments.isEmpty() ? View.GONE : View.VISIBLE);
        btnAdd.setText(editing < 0 ? "＋ 加入片段" : "更新片段 " + (editing + 1));
        btnAddL.setText(editing < 0 ? "＋ 片段" : "更新 " + (editing + 1));
        btnSegsL.setText(segments.isEmpty() ? "片段/匯出" : "片段(" + segments.size() + ")/匯出");
        timeline.setSegments(segments);
        setExportEnabled(!segments.isEmpty());
        if (!segments.isEmpty() && info != null && !ExportService.running) {
            long est = info.durationUs > 0 ? (long) (info.sizeBytes * (sum / (double) info.durationUs)) : 0;
            status.setText(String.format(Locale.US, "合計 %s，預估輸出約 %s（原檔 %s）",
                    fmt(sum), size(est), size(info.sizeBytes)));
        }
    }

    private static final int OP_UP = 0, OP_DOWN = 1, OP_EDIT = 2, OP_DELETE = 3;

    private void addSegOp(LinearLayout r, String label, final int op, final int idx, boolean enabled) {
        Button b = button(label, 0, op == OP_DELETE ? 2 : 1);
        b.setTextSize(12);
        b.setPadding(dp(6), dp(7), dp(6), dp(7));
        b.setEnabled(enabled);
        b.setAlpha(enabled ? 1f : 0.3f);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { segmentOp(op, idx); }
        });
        addWeighted(r, b);
    }

    private void segmentOp(int op, int idx) {
        if (idx >= segments.size()) return;
        if (op == OP_EDIT) {
            if (editing == idx) {
                editing = -1;
            } else {
                editing = idx;
                selStartUs = segments.get(idx)[0];
                selEndUs = segments.get(idx)[1];
                updateSel();
                stopPreview();
                video.pause();
                seekTo(selStartUs);
                toast("調整起點／終點後，按「更新」");
                if (segDialog != null) segDialog.dismiss();
            }
        } else {
            editing = -1; // 順序變了，索引不再可靠
            if (op == OP_DELETE) segments.remove(idx);
            else java.util.Collections.swap(segments, idx, op == OP_UP ? idx - 1 : idx + 1);
        }
        refreshSegments();
        saveDraft();
    }

    // ---------------------------------------------------------------- actions

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
            requestLoad(data.getData());
        }
    }

    /** 使用者選了影片。目前的片段已存成草稿；只有草稿之後可能打不開時才需要確認。 */
    private void requestLoad(final Uri u) {
        if (u.equals(uri) && info != null) return; // 選了同一支，保留目前的編輯
        long[] waiting = restore == null ? null : restore.getLongArray("segments");
        int n = Math.max(segments.size(), waiting == null ? 0 : waiting.length / 2);
        if (n == 0 || uri == null || "media".equals(uri.getAuthority())) {
            if (n > 0 && !u.equals(uri)) toast("原影片的 " + n + " 個片段已存成草稿");
            load(u);
            return;
        }
        alert("要換影片嗎？", "目前的影片來自其他 app 的分享，換掉後可能無法再接續這 " + n + " 個片段。")
                .setPositiveButton("換影片", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int which) { load(u); }
                })
                .setNegativeButton("保留目前的", null)
                .show();
    }

    private void load(final Uri u) {
        uri = u;
        loadError = null;
        info = null;
        AppLog.i("LOAD", "載入 " + u);
        restore = null;
        stopPreview();
        editing = -1;
        segments.clear();
        refreshSegments();
        setExportEnabled(false);
        if (!ExportService.running) status.setText("分析關鍵幀中…");
        infoLabel.setText("");
        showAudioTracks(null);
        timeline.setData(0, null);
        curUs = selStartUs = selEndUs = 0;
        updateSel();
        updateTime(0);
        resumePlay = false;
        mediaPlayer = null;
        emptyHint.setText("載入中…");
        emptyHint.setVisibility(View.VISIBLE);
        video.setVideoURI(u);
        final int seq = ++loadSeq;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final VideoInfo vi = VideoInfo.analyze(MainActivity.this, u);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (seq != loadSeq) return; // 已改選別的影片
                            info = vi;
                            AppLog.videoSummary = vi.containerMime + " " + size(vi.sizeBytes) + " " + fmt(vi.durationUs)
                                    + " 關鍵幀" + vi.keyframes.length + " 旋轉" + vi.rotation + "\n" + vi.description;
                            AppLog.i("LOAD", "分析完成 " + AppLog.videoSummary);
                            showAudioTracks(vi);
                            timeline.setData(vi.durationUs, vi.keyframes);
                            selStartUs = vi.keyframes.length > 0 ? vi.keyframes[0] : 0;
                            selEndUs = vi.durationUs;
                            infoLabel.setText(String.format(Locale.US, "%s｜%s｜%s｜關鍵幀 %d 個｜旋轉 %d°\n%s",
                                    vi.containerMime, size(vi.sizeBytes), fmt(vi.durationUs),
                                    vi.keyframes.length, vi.rotation, vi.description));
                            updateSel();
                            if (!ExportService.running) {
                                status.setText(vi.videoSupported ? "起點會自動對齊到關鍵幀；終點可在任意幀。"
                                        : "這支影片的編碼無法無損寫入 MP4／WebM，不能匯出。");
                            }
                            if (!vi.videoSupported) toast("這支影片的編碼無法無損匯出");
                            if (restore != null) applyRestore();
                            else offerDraftFor(u, seq);
                        }
                    });
                } catch (final Exception e) {
                    AppLog.e("LOAD", "分析失敗", e);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (seq != loadSeq) return;
                            loadError = "分析失敗：" + (e.getMessage() != null ? e.getMessage() : e.toString());
                            status.setText(loadError);
                            // 橫向沒有顯示狀態文字，所以也用提示告知
                            Toast.makeText(MainActivity.this, loadError, Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }).start();
    }

    /** 影片是否已可編輯；還不行時告訴使用者原因。 */
    private boolean ready() {
        if (info != null) return true;
        toast(uri == null ? "請先選擇影片" : loadError != null ? loadError : "還在分析影片，請稍候");
        return false;
    }

    /** 目前位置（微秒）。 */
    private long posUs() {
        if (video.isPlaying()) curUs = video.getCurrentPosition() * 1000L;
        return curUs;
    }

    private void showPlaying(boolean playing) {
        String t = playing ? "⏸ 暫停" : "▶ 播放";
        if (!t.contentEquals(btnPlay.getText())) btnPlay.setText(t);
    }

    /**
     * 定位到指定時間。Android 8+ 用 SEEK_CLOSEST 顯示真正那一幀；
     * 較舊版本只能停在前一個關鍵幀。
     */
    private void seekTo(long us) {
        curUs = Math.max(0, info != null ? Math.min(us, info.lastFrameUs) : us);
        timeline.jumpToMs((int) (curUs / 1000));
        updateTime(curUs / 1000);
        if (mediaPlayer != null && Build.VERSION.SDK_INT >= 26) {
            try { // API 26 的方法，編譯用的 android.jar 沒有，改用反射
                // 播放器會顯示「時間 >= 目標」的第一幀，所以毫秒要無條件捨去，才不會跳過目標幀
                MediaPlayer.class.getMethod("seekTo", long.class, int.class)
                        .invoke(mediaPlayer, curUs / 1000, 3 /* SEEK_CLOSEST */);
                return;
            } catch (Exception e) { // 播放器已被 VideoView 釋放，重建後會再定位一次
                mediaPlayer = null;
            }
        }
        video.seekTo((int) ((curUs + 999) / 1000));
    }

    private void togglePlay() {
        if (!ready()) return;
        if (preview != null) { endPreview(); return; } // 試播中按暫停，等同停止試播
        if (video.isPlaying()) {
            posUs();
            video.pause();
            // 重新定位一次，讓畫面與記錄的位置是同一幀，設終點才準（舊版只能停在關鍵幀，不做）
            if (Build.VERSION.SDK_INT >= 26) seekTo(curUs);
        }
        else video.start();
        showPlaying(video.isPlaying());
    }

    // ---------------------------------------------------------------- 試播

    /** 試播中的片段，null = 沒有在試播。 */
    private List<long[]> preview;
    private int previewIdx;
    /** 剛跳到片段開頭，播放位置還沒更新，先不判斷是否播完。 */
    private boolean previewSeeking;
    private long previewSeekAt;

    private final Runnable previewTick = new Runnable() {
        @Override public void run() {
            if (preview == null) return;
            long[] s = preview.get(previewIdx);
            long pos = posUs();
            if (previewSeeking) {
                boolean arrived = pos >= s[0] - 100_000L && pos < s[1];
                if (arrived || android.os.SystemClock.uptimeMillis() - previewSeekAt > 3000) previewSeeking = false;
            } else if (pos >= s[1]) {
                nextPreview();
                if (preview == null) return;
            }
            ui.postDelayed(this, 25);
        }
    };

    private void previewSelection() {
        if (preview != null) { endPreview(); return; }
        if (!ready()) return;
        if (selEndUs <= selStartUs) { toast("終點必須在起點之後"); return; }
        List<long[]> one = new ArrayList<>();
        one.add(new long[]{selStartUs, selEndUs});
        startPreview(one);
    }

    private void previewAll() {
        if (preview != null) { endPreview(); return; }
        if (!ready() || segments.isEmpty()) return;
        if (segDialog != null) segDialog.dismiss();
        startPreview(new ArrayList<>(segments));
        if (preview != null && segments.size() > 1) toast("試播換段時會稍停，匯出的成品不會");
    }

    private void startPreview(List<long[]> list) {
        if (mediaPlayer == null) { toast("預覽還沒準備好，或這支影片無法預覽"); return; }
        preview = list;
        previewIdx = 0;
        btnPreviewSel.setText("■ 停止試播");
        btnPreviewAll.setText("■ 停止試播");
        playPreviewSegment();
        ui.removeCallbacks(previewTick);
        ui.post(previewTick);
    }

    private void playPreviewSegment() {
        previewSeeking = true;
        previewSeekAt = android.os.SystemClock.uptimeMillis();
        seekTo(preview.get(previewIdx)[0]);
        video.start();
    }

    private void nextPreview() {
        if (previewIdx + 1 < preview.size()) {
            previewIdx++;
            playPreviewSegment();
        } else {
            endPreview();
        }
    }

    /** 結束試播並暫停在目前位置。 */
    private void endPreview() {
        long pos = Math.min(posUs(), preview.get(previewIdx)[1] - info.frameUs + 1);
        stopPreview();
        video.pause();
        if (Build.VERSION.SDK_INT >= 26) seekTo(pos);
    }

    /** 只離開試播狀態，不影響播放器。 */
    private void stopPreview() {
        if (preview == null) return;
        preview = null;
        ui.removeCallbacks(previewTick);
        btnPreviewSel.setText("試播範圍");
        btnPreviewAll.setText("▶ 依序試播全部");
    }

    /** 畫面上這一幀所涵蓋的最後時間點；定位時間可能略早於該幀的時間戳。 */
    private long frameEndUs() { return posUs() + info.frameUs - 1; }

    private void jumpKeyframe(boolean next) {
        if (!ready()) return;
        long target = next ? info.nextKeyframe(frameEndUs()) : info.prevKeyframe(posUs() - 1000);
        if (target < 0) { toast(next ? "已是最後一個關鍵幀" : "已是第一個關鍵幀"); return; }
        stopPreview();
        video.pause();
        seekTo(target);
    }

    private void stepFrame(boolean next) {
        if (!ready()) return;
        long target = posUs() + (next ? info.frameUs : -info.frameUs);
        stopPreview();
        video.pause();
        seekTo(target);
    }

    private void skip(long us) {
        if (!ready()) return;
        stopPreview();
        boolean playing = video.isPlaying();
        seekTo(posUs() + us);
        if (playing) video.start();
    }

    private void setStart() {
        if (!ready()) return;
        selStartUs = info.snapBack(frameEndUs());
        if (selEndUs <= selStartUs) selEndUs = info.durationUs;
        updateSel();
        if (!segments.isEmpty()) saveDraft();
    }

    private void setEnd() {
        if (!ready()) return;
        // 停在最後一幀時取到片尾，保留比影片稍長的聲音
        long end = posUs() / 1000 >= info.lastFrameUs / 1000 ? info.durationUs
                : Math.min(info.durationUs, frameEndUs());
        if (posUs() <= selStartUs) { toast("終點必須在起點之後"); return; }
        selEndUs = end;
        updateSel();
        if (!segments.isEmpty()) saveDraft();
    }

    private void addSegment() {
        if (!ready()) return;
        if (selEndUs <= selStartUs) { toast("終點必須在起點之後"); return; }
        int overlap = -1;
        for (int i = 0; i < segments.size(); i++) {
            if (i == editing) continue;
            long[] s = segments.get(i);
            if (s[0] == selStartUs && s[1] == selEndUs) { toast("這個範圍已經是片段 " + (i + 1)); return; }
            if (overlap < 0 && selStartUs < s[1] && s[0] < selEndUs) overlap = i;
        }
        long[] seg = {selStartUs, selEndUs};
        if (editing >= 0) segments.set(editing, seg); else segments.add(seg);
        AppLog.i("EDIT", (editing >= 0 ? "更新片段" + (editing + 1) : "加入片段") + " " + selStartUs + " -> " + selEndUs);
        editing = -1;
        if (overlap >= 0) toast("與片段 " + (overlap + 1) + " 重疊，重疊處會重複出現");
        refreshSegments();
        saveDraft();
    }

    private void updateSel() {
        selLabel.setText(fmt(selStartUs) + " → " + fmt(selEndUs));
        timeline.setSelection(selStartUs, selEndUs);
    }

    private void updateTime(long ms) {
        timeLabel.setText((preview == null ? "" : "試播 " + (previewIdx + 1) + "/" + preview.size() + "  ")
                + fmt(ms * 1000L) + " / " + fmt(info != null ? info.durationUs : 0));
    }

    private final ExportService.Listener exportListener = new ExportService.Listener() {
        @Override public void onProgress(float f) {
            if (ExportService.isCancelling()) return;
            showExporting(true);
            progress.setProgress((int) (f * 100));
            status.setText(String.format(Locale.US, "匯出中 %d%%（可切到背景或鎖屏）", (int) (f * 100)));
        }
        @Override public void onCancelled(String message) {
            showExporting(false);
            status.setText(message);
            setExportEnabled(!segments.isEmpty());
        }
        @Override public void onDone(String message) {
            showExporting(false);
            status.setText(message);
            setExportEnabled(!segments.isEmpty());
            toast(ExportService.lastOutput == null ? "匯出完成" : landscape()
                    ? "匯出完成，可在「片段/匯出」播放或分享" : "匯出完成，可播放或分享");
        }
        @Override public void onError(String message) {
            showExporting(false);
            status.setText(message);
            setExportEnabled(!segments.isEmpty());
            toast("匯出失敗，請看日誌");
        }
    };

    @Override protected void onStart() {
        super.onStart();
        ExportService.listener = exportListener;
        syncExport();
        ui.removeCallbacks(ticker);
        ui.post(ticker);
    }

    @Override protected void onPause() {
        posUs(); // 離開畫面後播放器會被釋放，先記住位置
        stopPreview();
        video.pause();
        resumePlay = false;
        super.onPause();
    }

    private void showExporting(boolean on) {
        progress.setVisibility(on ? View.VISIBLE : View.GONE);
        btnCancel.setVisibility(on ? View.VISIBLE : View.GONE);
        resultRow.setVisibility(!on && ExportService.lastOutput != null ? View.VISIBLE : View.GONE);
    }

    private void openResult(boolean share) {
        if (ExportService.lastOutput == null) return;
        try {
            startActivity(share ? ExportService.shareIntent(this) : ExportService.playIntent(this));
        } catch (RuntimeException e) {
            AppLog.e("SHARE", "無法開啟成品", e);
            toast("無法開啟成品");
        }
    }

    @Override protected void onStop() {
        ui.removeCallbacks(ticker);
        if (ExportService.listener == exportListener) ExportService.listener = null;
        super.onStop();
    }

    private boolean landscape() {
        return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    /** 回到前景時，同步背景匯出的狀態。 */
    private void syncExport() {
        if (ExportService.running) {
            setExportEnabled(false);
            showExporting(true);
            progress.setProgress((int) (ExportService.lastProgress * 100));
            status.setText(String.format(Locale.US, "匯出中 %d%%（背景執行中）", (int) (ExportService.lastProgress * 100)));
        } else if (ExportService.lastMessage != null) {
            showExporting(false);
            status.setText(ExportService.lastMessage);
            ExportService.lastMessage = null;
            setExportEnabled(!segments.isEmpty());
        } else if (progress.getVisibility() == View.VISIBLE) { // 結果已由另一個畫面顯示
            showExporting(false);
            status.setText("匯出已結束");
            setExportEnabled(!segments.isEmpty());
        } else {
            showExporting(false); // 畫面重建後，補上播放／分享按鈕
        }
    }

    private void export() {
        if (info == null || segments.isEmpty()) return;
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            // 需要通知權限才看得到背景進度；不論是否允許，匯出都會照常進行
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 9);
        }
        ExportService.Job job = new ExportService.Job();
        job.uri = uri;
        job.info = info;
        job.segments = new ArrayList<>(segments);
        job.audio = new java.util.HashSet<>();
        for (CheckBox cb : audioChecks) if (cb.isChecked()) job.audio.add((Integer) cb.getTag());
        job.draft = Drafts.raw(this, uri);
        AppLog.i("EXPORT", "按下匯出 片段數=" + job.segments.size() + " 音軌=" + job.audio);
        if (!ExportService.start(this, job)) { toast("已有匯出正在進行"); return; }
        setExportEnabled(false);
        progress.setProgress(0);
        showExporting(true);
        status.setText("匯出中 0%（可切到背景或鎖屏）");
    }

    // ---------------------------------------------------------------- helpers

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    static String fmt(long us) {
        long ms = Math.max(0, us) / 1000;
        long m = ms / 60000, s = (ms / 1000) % 60, r = ms % 1000;
        return String.format(Locale.US, "%02d:%02d.%03d", m, s, r);
    }

    static String size(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", b / 1048576.0);
        return String.format(Locale.US, "%.2f GB", b / 1073741824.0);
    }
}
