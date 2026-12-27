package io.catusdrop.app;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int BACKGROUND = 0xfff5f7f5;
    private static final int PAPER = Color.WHITE;
    private static final int INK = 0xff172922;
    private static final int MUTED = 0xff536860;
    private static final int GREEN = 0xff096b55;
    private static final int PALE_GREEN = 0xffe3f0e9;
    private static final int AMBER = 0xff834518;
    private static final int PALE_AMBER = 0xffffeee1;
    private static final int BORDER = 0xffdfe7e1;
    private static final int NOTIFICATIONS_REQUEST = 1;
    private static final long REFRESH_INTERVAL = 1500L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            readTasks();
            main.postDelayed(this, REFRESH_INTERVAL);
        }
    };

    private boolean visible;
    private boolean reading;
    private boolean checkedRecovery;
    private String activeId;
    private int percent;
    private List<Store.Row> tasks = Collections.emptyList();
    private ListView list;
    private TaskAdapter adapter;
    private TextView workingCount;
    private TextView attentionCount;
    private TextView completedCount;
    private TextView pairing;
    private TextView retryAll;
    private TextView notifications;
    private TextView loadError;
    private View empty;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        checkedRecovery = saved != null && saved.getBoolean("checkedRecovery");

        LinearLayout root = column();
        root.setBackgroundColor(BACKGROUND);
        setContentView(root);
        configureWindow(root);

        root.addView(toolbar(), new LinearLayout.LayoutParams(-1, -2));

        list = new ListView(this);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        list.setVerticalScrollBarEnabled(false);
        list.setClipToPadding(false);
        list.setPadding(dp(20), 0, dp(20), dp(12));
        list.setItemsCanFocus(true);
        list.addHeaderView(overview(), null, false);
        adapter = new TaskAdapter();
        list.setAdapter(adapter);
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        updateSettings();
        main.post(poll);
    }

    @Override
    protected void onPause() {
        visible = false;
        main.removeCallbacks(poll);
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("checkedRecovery", checkedRecovery);
        super.onSaveInstanceState(out);
    }

    @Override
    protected void onDestroy() {
        reader.shutdownNow();
        super.onDestroy();
    }

    private void configureWindow(LinearLayout root) {
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) controller.setSystemBarsAppearance(lightBars, lightBars);
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                            | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attributes);
        if (Build.VERSION.SDK_INT >= 29) {
            getWindow().setStatusBarContrastEnforced(false);
            getWindow().setNavigationBarContrastEnforced(false);
        }
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets safe = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return WindowInsets.CONSUMED;
            }
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
    }

    private View toolbar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(20), dp(8), dp(20), dp(12));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.icon);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams icon = new LinearLayout.LayoutParams(dp(34), dp(34));
        icon.setMarginEnd(dp(10));
        bar.addView(mark, icon);
        TextView heading = label(getString(R.string.app_name), 24, INK, true);
        heading.setAccessibilityHeading(true);
        bar.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(action("刷新", GREEN, PALE_GREEN, () -> {
            updateSettings();
            if (hasReceiver()) {
                checkedRecovery = true;
                startTransfer(null, true);
            }
            readTasks();
        }));
        return bar;
    }

    private View overview() {
        LinearLayout top = column();
        top.setPadding(0, 0, 0, dp(8));
        LinearLayout summary = new LinearLayout(this);
        summary.setBaselineAligned(false);
        summary.setPadding(dp(10), dp(13), dp(10), dp(13));
        summary.setBackground(shape(PAPER, 18, BORDER));
        workingCount = metric(summary, "处理中", GREEN);
        attentionCount = metric(summary, "需处理", AMBER);
        completedCount = metric(summary, "已完成", INK);
        top.addView(summary, new LinearLayout.LayoutParams(-1, -2));

        pairing = notice(top, "未配对转写服务，不影响发送到 Mac。", AMBER, PALE_AMBER);
        loadError = notice(top, "暂时无法读取任务。可以点右上角刷新。", AMBER, PALE_AMBER);
        loadError.setVisibility(View.GONE);

        retryAll = action("重试全部", Color.WHITE, GREEN, () -> startTransfer("*", true));
        LinearLayout.LayoutParams retryLayout = new LinearLayout.LayoutParams(-2, -2);
        retryLayout.topMargin = dp(10);
        top.addView(retryAll, retryLayout);
        retryAll.setVisibility(View.GONE);

        notifications = action("开启进度通知", GREEN, PALE_GREEN, this::openNotifications);
        LinearLayout.LayoutParams notifyLayout = new LinearLayout.LayoutParams(-2, -2);
        notifyLayout.topMargin = dp(10);
        top.addView(notifications, notifyLayout);

        LinearLayout emptyCard = column();
        emptyCard.setGravity(Gravity.CENTER_HORIZONTAL);
        emptyCard.setPadding(dp(22), dp(27), dp(22), dp(28));
        emptyCard.setBackground(shape(PAPER, 18, BORDER));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.icon);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        emptyCard.addView(icon, new LinearLayout.LayoutParams(dp(44), dp(44)));
        TextView heading = label("还没有任务", 18, INK, true);
        heading.setAccessibilityHeading(true);
        LinearLayout.LayoutParams emptyHeading = new LinearLayout.LayoutParams(-2, -2);
        emptyHeading.topMargin = dp(12);
        emptyCard.addView(heading, emptyHeading);
        TextView guide = label(getString(R.string.share_guide, getString(R.string.app_name)), 14, MUTED, false);
        guide.setGravity(Gravity.CENTER);
        guide.setLineSpacing(dp(4), 1f);
        LinearLayout.LayoutParams emptyGuide = new LinearLayout.LayoutParams(-1, -2);
        emptyGuide.topMargin = dp(6);
        emptyCard.addView(guide, emptyGuide);
        LinearLayout.LayoutParams emptyLayout = new LinearLayout.LayoutParams(-1, -2);
        emptyLayout.topMargin = dp(14);
        top.addView(emptyCard, emptyLayout);
        empty = emptyCard;
        empty.setVisibility(View.GONE);
        return top;
    }

    private boolean hasReceiver() {
        return Api.paired(this) || new java.io.File(getFilesDir(), "mac.json").isFile();
    }

    private void updateSettings() {
        pairing.setVisibility(Api.paired(this) ? View.GONE : View.VISIBLE);
        NotificationManager manager = getSystemService(NotificationManager.class);
        notifications.setVisibility(manager.areNotificationsEnabled() ? View.GONE : View.VISIBLE);
    }

    private void openNotifications() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            boolean requested = getPreferences(MODE_PRIVATE).getBoolean("requestedNotifications", false);
            if (!requested || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                getPreferences(MODE_PRIVATE).edit().putBoolean("requestedNotifications", true).apply();
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATIONS_REQUEST);
                return;
            }
        }
        Intent settings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        settings.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        startActivity(settings);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request == NOTIFICATIONS_REQUEST) updateSettings();
    }

    private void startTransfer(String retry, boolean initiatedByUser) {
        if (!hasReceiver()) {
            updateSettings();
            Toast.makeText(this, "请先配对转写服务", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Transfer.start(this, retry);
            if (retry != null) Toast.makeText(this, "已提交重试", Toast.LENGTH_SHORT).show();
            readTasks();
        } catch (RuntimeException problem) {
            if (initiatedByUser) {
                Toast.makeText(this, "暂时无法启动任务，请稍后再试", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void readTasks() {
        if (reading || !visible) return;
        reading = true;
        reader.execute(() -> {
            List<Store.Row> rows;
            try {
                rows = Store.get(this).select("ORDER BY CASE WHEN state = 'source'"
                        + " OR (due = ? AND state <> 'done') THEN 0 WHEN state = 'done' THEN 2 ELSE 1 END,"
                        + " created DESC, id", String.valueOf(Store.PAUSED));
            } catch (RuntimeException problem) {
                main.post(() -> {
                    reading = false;
                    if (visible) loadError.setVisibility(View.VISIBLE);
                });
                return;
            }
            main.post(() -> {
                reading = false;
                if (visible) showTasks(rows);
            });
        });
    }

    private void showTasks(List<Store.Row> rows) {
        loadError.setVisibility(View.GONE);
        empty.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
        if (!checkedRecovery) {
            checkedRecovery = true;
            resumeWaitingTasks(rows);
        }

        String nextActive = Engine.activeId;
        int nextPercent = Engine.percent;
        boolean progressChanged = !Objects.equals(nextActive, activeId) || nextPercent != percent;
        activeId = nextActive;
        percent = nextPercent;
        if (sameTasks(tasks, rows)) {
            if (progressChanged) adapter.updateVisibleProgress();
            return;
        }

        int first = list.getFirstVisiblePosition();
        View firstView = list.getChildAt(0);
        int offset = firstView == null ? 0 : firstView.getTop() - list.getPaddingTop();
        String anchor = first > 0 && first <= tasks.size() ? tasks.get(first - 1).id : null;
        tasks = rows;

        int working = 0;
        int attention = 0;
        int completed = 0;
        int retryable = 0;
        for (Store.Row row : tasks) {
            if (Store.DONE.equals(row.state)) completed++;
            else if (needsAttention(row)) attention++;
            else working++;
            if (canRetry(row)) retryable++;
        }
        setMetric(workingCount, "处理中", working);
        setMetric(attentionCount, "需处理", attention);
        setMetric(completedCount, "已完成", completed);
        retryAll.setText(retryable > 1 ? "重试全部（" + retryable + "）" : "重试全部");
        retryAll.setVisibility(retryable > 1 ? View.VISIBLE : View.GONE);

        adapter.notifyDataSetChanged();
        if (anchor != null) {
            for (int index = 0; index < tasks.size(); index++) {
                if (anchor.equals(tasks.get(index).id)) {
                    first = index + 1;
                    break;
                }
            }
        }
        list.setSelectionFromTop(Math.min(first, tasks.size()), offset);
    }

    private void resumeWaitingTasks(List<Store.Row> rows) {
        if (!TextUtils.isEmpty(Engine.activeId) || !hasReceiver()) return;
        long now = System.currentTimeMillis();
        for (Store.Row row : rows) {
            if (Store.DONE.equals(row.state) || Store.SOURCE.equals(row.state)) continue;
            if (row.due != Store.PAUSED || (Api.paired(this) && "请先配对服务器".equals(row.message))) {
                startTransfer(null, false);
                return;
            }
        }
    }

    private static boolean sameTasks(List<Store.Row> previous, List<Store.Row> current) {
        if (previous.size() != current.size()) return false;
        for (int index = 0; index < previous.size(); index++) {
            Store.Row first = previous.get(index);
            Store.Row second = current.get(index);
            if (first.created != second.created || first.attempts != second.attempts
                    || first.paused() != second.paused() || !Objects.equals(first.id, second.id)
                    || !Objects.equals(first.name, second.name) || !Objects.equals(first.state, second.state)
                    || !Objects.equals(first.title, second.title) || !Objects.equals(first.status, second.status)
                    || !Objects.equals(first.message, second.message)) {
                return false;
            }
        }
        return true;
    }

    private static boolean needsAttention(Store.Row row) {
        return Store.SOURCE.equals(row.state) || row.paused();
    }

    private static boolean canRetry(Store.Row row) {
        return !Store.SOURCE.equals(row.state) && row.paused();
    }

    private final class TaskAdapter extends BaseAdapter {
        @Override public int getCount() { return tasks.size(); }
        @Override public Store.Row getItem(int position) { return tasks.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View recycled, ViewGroup parent) {
            RowView rowView = recycled instanceof RowView ? (RowView) recycled : new RowView();
            rowView.bind(getItem(position));
            return rowView;
        }

        void updateVisibleProgress() {
            for (int index = 0; index < list.getChildCount(); index++) {
                View child = list.getChildAt(index);
                if (child instanceof RowView) ((RowView) child).updateProgress();
            }
        }
    }

    private final class RowView extends LinearLayout {
        private final TextView title;
        private final TextView sourceName;
        private final TextView badge;
        private final TextView time;
        private final TextView detail;
        private final TextView retry;
        private final ProgressBar progress;
        private Store.Row row;

        RowView() {
            super(MainActivity.this);
            setOrientation(VERTICAL);
            setPadding(0, 0, 0, dp(9));

            LinearLayout card = column();
            card.setPadding(dp(15), dp(13), dp(15), dp(13));
            card.setBackground(shape(PAPER, 16, BORDER));
            addView(card, new LayoutParams(-1, -2));

            LinearLayout firstLine = new LinearLayout(MainActivity.this);
            firstLine.setGravity(Gravity.TOP);
            card.addView(firstLine, new LayoutParams(-1, -2));

            title = label("", 16, INK, true);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            LayoutParams titleLayout = new LayoutParams(0, -2, 1);
            titleLayout.setMarginEnd(dp(8));
            firstLine.addView(title, titleLayout);

            badge = label("", 12, GREEN, true);
            badge.setGravity(Gravity.CENTER);
            badge.setPadding(dp(8), dp(4), dp(8), dp(4));
            firstLine.addView(badge, new LayoutParams(-2, -2));

            sourceName = label("", 13, MUTED, false);
            sourceName.setMaxLines(1);
            sourceName.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(sourceName, spaced(4));

            time = label("", 13, MUTED, false);
            card.addView(time, spaced(3));

            detail = label("", 13, MUTED, false);
            detail.setLineSpacing(dp(3), 1f);
            card.addView(detail, spaced(7));

            progress = new ProgressBar(MainActivity.this, null, android.R.attr.progressBarStyleHorizontal);
            progress.setMax(100);
            progress.setProgressTintList(ColorStateList.valueOf(GREEN));
            progress.setIndeterminateTintList(ColorStateList.valueOf(GREEN));
            progress.setProgressBackgroundTintList(ColorStateList.valueOf(PALE_GREEN));
            progress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LayoutParams progressLayout = new LayoutParams(-1, dp(5));
            progressLayout.topMargin = dp(9);
            card.addView(progress, progressLayout);

            retry = action("重试", GREEN, PALE_GREEN, () -> {
                if (row != null) startTransfer(row.id, true);
            });
            LayoutParams retryLayout = new LayoutParams(-2, -2);
            retryLayout.topMargin = dp(9);
            card.addView(retry, retryLayout);
        }

        void bind(Store.Row item) {
            row = item;
            String name = TextUtils.isEmpty(row.name) ? "文件" : row.name;
            boolean generatedTitle = !TextUtils.isEmpty(row.title) && !row.title.equals(name);
            title.setText(generatedTitle ? row.title : name);
            sourceName.setText(generatedTitle ? name : "");
            sourceName.setVisibility(generatedTitle ? VISIBLE : GONE);
            time.setText(DateUtils.formatDateTime(MainActivity.this, row.created,
                    DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_ABBREV_MONTH));
            retry.setContentDescription("重试 " + title.getText());
            retry.setVisibility(canRetry(row) ? VISIBLE : GONE);
            boolean attention = needsAttention(row);
            badge.setTextColor(attention ? AMBER : GREEN);
            badge.setBackground(shape(attention ? PALE_AMBER : PALE_GREEN, 9, 0));
            updateProgress();
        }

        void updateProgress() {
            if (row == null) return;
            boolean active = row.id.equals(activeId) && !needsAttention(row);
            String state;
            String explanation = "";
            switch (row.state) {
                case Store.SOURCE:
                    state = "未处理";
                    explanation = TextUtils.isEmpty(row.message) ? "请在原应用重新分享这份文件。" : row.message;
                    break;
                case Store.RETRY:
                    state = row.paused() ? "处理失败" : "等待重试";
                    if (row.paused()) explanation = TextUtils.isEmpty(row.message) ? "可以重新提交转写任务。" : row.message;
                    break;
                case Store.DONE:
                    state = Store.MAC.equals(row.sourceType) ? "已发到 Mac" : "已完成";
                    break;
                case Store.MAC:
                    state = active ? "发到 Mac" : "等待传输";
                    if (!active) explanation = row.message;
                    break;
                case Store.CHECK:
                    state = serverState(row.status);
                    break;
                case Store.UPLOAD:
                    state = active ? "上传音频" : "等待上传";
                    break;
                default:
                    state = active ? "准备音频" : "等待处理";
            }
            if (row.paused() && !Store.SOURCE.equals(row.state) && !Store.RETRY.equals(row.state)) {
                state = "已暂停";
                explanation = TextUtils.isEmpty(row.message) ? "可重试这条任务。" : row.message;
            } else if ("等待网络连接".equals(row.message) && !active && !needsAttention(row)) {
                state = "等待连接";
                explanation = "联网后继续处理。";
            } else if (row.attempts > 0 && !active && !needsAttention(row) && !Store.DONE.equals(row.state)) {
                state = "等待自动重试";
            }

            boolean showProgress = active && (Store.NEW.equals(row.state) || Store.UPLOAD.equals(row.state) || Store.MAC.equals(row.state));
            if (showProgress && percent >= 0) state += " " + Math.min(percent, 100) + "%";
            if (!TextUtils.equals(badge.getText(), state)) badge.setText(state);
            if (!TextUtils.equals(detail.getText(), explanation)) detail.setText(explanation);
            int detailVisibility = explanation.isEmpty() ? GONE : VISIBLE;
            if (detail.getVisibility() != detailVisibility) detail.setVisibility(detailVisibility);
            if (showProgress) {
                progress.setIndeterminate(percent < 0);
                if (percent >= 0) progress.setProgress(Math.min(percent, 100));
            }
            int progressVisibility = showProgress ? VISIBLE : GONE;
            if (progress.getVisibility() != progressVisibility) progress.setVisibility(progressVisibility);
        }
    }

    private static String serverState(String status) {
        if ("queued".equals(status)) return "等待转写";
        if ("transcribing".equals(status)) return "正在转写";
        if ("polishing".equals(status)) return "正在润色";
        if ("saving".equals(status)) return "正在写入笔记";
        return "正在处理";
    }

    private TextView metric(LinearLayout summary, String title, int color) {
        LinearLayout cell = column();
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView number = label("0", 27, color, true);
        TextView caption = label(title, 13, MUTED, false);
        number.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        caption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        cell.addView(number);
        cell.addView(caption);
        cell.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        cell.setContentDescription(title + " 0 条");
        summary.addView(cell, new LinearLayout.LayoutParams(0, -2, 1));
        return number;
    }

    private void setMetric(TextView number, String label, int count) {
        number.setText(String.valueOf(count));
        ((View) number.getParent()).setContentDescription(label + " " + count + " 条");
    }

    private TextView notice(LinearLayout parent, String message, int foreground, int background) {
        TextView notice = label(message, 14, foreground, false);
        notice.setPadding(dp(12), dp(10), dp(12), dp(10));
        notice.setBackground(shape(background, 12, 0));
        parent.addView(notice, spaced(10));
        return notice;
    }

    private TextView action(String title, int foreground, int background, Runnable run) {
        TextView button = new TextView(this) {
            @Override
            public CharSequence getAccessibilityClassName() {
                return android.widget.Button.class.getName();
            }
        };
        button.setText(title);
        button.setTextSize(14);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setTextColor(foreground);
        button.setMinHeight(dp(48));
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(14), 0, dp(14), 0);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x20096b55),
                shape(background, 12, 0), null));
        button.setFocusable(true);
        button.setOnClickListener(view -> run.run());
        return button;
    }

    private TextView label(String content, int size, int color, boolean strong) {
        TextView text = new TextView(this);
        text.setText(content);
        text.setTextSize(size);
        text.setTextColor(color);
        text.setTypeface(Typeface.create(strong ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return text;
    }

    private LinearLayout column() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        return container;
    }

    private LinearLayout.LayoutParams spaced(int margin) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(margin);
        return layout;
    }

    private GradientDrawable shape(int color, int radius, int stroke) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        if (stroke != 0) background.setStroke(dp(1), stroke);
        return background;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
