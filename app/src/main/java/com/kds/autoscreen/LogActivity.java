package com.kds.autoscreen;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 「运行记录」页：直接在手机上看过去每次定时任务做了什么。
 *
 * 数据来自 {@link RunLog}（files/run.log），最新的排在最上面。
 * 只读展示，不依赖电脑，也没有网络请求。
 */
public class LogActivity extends Activity {

    private TextView subtitle;
    private TextView content;
    private TextView empty;
    private ScrollView scroll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF2F4F7);
        root.setPadding(dp(12), dp(12), dp(12), dp(12));

        // ---------- 头部卡片 ----------
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackground(card(Color.WHITE, 12));
        header.setPadding(dp(16), dp(14), dp(16), dp(14));

        subtitle = new TextView(this);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subtitle.setTextColor(0xFF4A5566);
        header.addView(subtitle);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, dp(10), 0, 0);

        Button refresh = makeButton("刷新");
        refresh.setOnClickListener(v -> {
            refresh();
            toast("已刷新");
        });
        bar.addView(refresh, weight(1f));

        Button copy = makeButton("复制全部");
        copy.setOnClickListener(v -> copyAll());
        bar.addView(copy, weight(1f));

        Button clear = makeButton("清空");
        clear.setOnClickListener(v -> confirmClear());
        bar.addView(clear, weight(1f));

        header.addView(bar);

        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---------- 记录内容 ----------
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setBackground(card(Color.WHITE, 12));

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setPadding(dp(14), dp(12), dp(14), dp(12));

        // ScrollView 只能有一个直接子 View，正文与空状态都放进这个容器里。
        LinearLayout scrollBody = new LinearLayout(this);
        scrollBody.setOrientation(LinearLayout.VERTICAL);

        content = new TextView(this);
        content.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        content.setTypeface(Typeface.MONOSPACE);
        content.setTextColor(0xFF2A3242);
        content.setLineSpacing(dp(3), 1f);
        content.setTextIsSelectable(true);
        scrollBody.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        empty = new TextView(this);
        empty.setText("还没有运行记录。\n\n到点执行一次任务，或点「测试解锁」，这里就会出现记录。");
        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        empty.setTextColor(0xFF9AA3B2);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(0, dp(80), 0, dp(80));
        empty.setVisibility(View.GONE);
        scrollBody.addView(empty, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(scrollBody, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        body.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView foot = new TextView(this);
        foot.setText("记录只存在本机，最多保留 800 条。");
        foot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        foot.setTextColor(0xFFA8B0BC);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(0, dp(4), 0, dp(10));
        body.addView(foot);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        blp.topMargin = dp(10);
        root.addView(body, blp);

        setContentView(root);
    }

    private void refresh() {
        String all = RunLog.readAll(this);
        int n = RunLog.count(this);
        subtitle.setText(n == 0 ? "暂无记录" : ("共 " + n + " 条　·　最新在最上面"));

        if (TextUtils.isEmpty(all)) {
            content.setVisibility(View.GONE);
            empty.setVisibility(View.VISIBLE);
        } else {
            content.setVisibility(View.VISIBLE);
            empty.setVisibility(View.GONE);
            content.setText(all);
            scroll.post(() -> scroll.scrollTo(0, 0));
        }
    }

    private void copyAll() {
        String all = RunLog.readAll(this);
        if (TextUtils.isEmpty(all)) {
            toast("没有可复制的记录");
            return;
        }
        ClipboardManager cm =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            toast("剪贴板不可用");
            return;
        }
        cm.setPrimaryClip(ClipData.newPlainText("AutoScreen 运行记录", all));
        toast("已复制 " + RunLog.count(this) + " 条记录");
    }

    private void confirmClear() {
        if (RunLog.count(this) == 0) {
            toast("没有记录");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("清空全部运行记录？")
                .setMessage("清空后无法恢复，不影响任务和闹钟设置。")
                .setPositiveButton("清空", (d, w) -> {
                    RunLog.clear(this);
                    refresh();
                    toast("已清空");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private LinearLayout.LayoutParams weight(float w) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        lp.rightMargin = dp(4);
        lp.leftMargin = dp(4);
        return lp;
    }

    private Button makeButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(4), dp(6), dp(4), dp(6));
        return b;
    }

    private GradientDrawable card(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
