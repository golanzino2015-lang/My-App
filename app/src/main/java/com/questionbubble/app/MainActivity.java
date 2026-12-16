package com.questionbubble.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Home: bubble status, play / hint buttons, and settings. */
public class MainActivity extends Activity {

    static final String APP_NAME = "Blast Bot";

    private LinearLayout content;
    private boolean firstRender = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!Prefs.onboarded(this)) {
            startActivity(new Intent(this, OnboardingActivity.class));
            finish();
            overridePendingTransition(0, 0);
            return;
        }
        getWindow().setDecorFitsSystemWindows(false);
        Fonts.init(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setBackground(Theme.background(this));
        Theme.insets(scroll, true, true, false);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(16), dp(20), dp(36));
        scroll.addView(content);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (content != null) render();
    }

    private void render() {
        content.removeAllViews();
        boolean access = Access.enabled(this);
        boolean visible = Prefs.bubbleVisible(this);
        int step = 0;

        add(Theme.text(this, APP_NAME, Theme.Type.HEADLINE), 8, step++);

        // ---- status card
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setPadding(dp(18), dp(18), dp(18), dp(18));
        hero.setBackground(Theme.rounded(Theme.SURFACE, dp(28), Theme.HAIRLINE, Math.max(1, dp(0.8f))));
        LinearLayout heroRow = new LinearLayout(this);
        heroRow.setOrientation(LinearLayout.HORIZONTAL);
        heroRow.setGravity(Gravity.CENTER_VERTICAL);
        OrbView orb = new OrbView(this, 10);
        orb.setDrawShadow(false);
        orb.setEnergy(0f);
        orb.setGlow(access && visible ? 0.4f : 0f);
        if (!(access && visible)) orb.setAlpha(0.45f);
        LinearLayout.LayoutParams op = new LinearLayout.LayoutParams(dp(78), dp(78));
        op.rightMargin = dp(12);
        heroRow.addView(orb, op);
        LinearLayout heroText = new LinearLayout(this);
        heroText.setOrientation(LinearLayout.VERTICAL);
        String state = !access ? "Needs access" : visible ? "Ready to play" : "Bubble is hidden";
        String sub = !access ? "Allow Accessibility so I can see and play the game"
                : visible ? "Open Block Blast and tap the bubble" : "Switch it on to bring it back";
        heroText.addView(Theme.text(this, state, Theme.Type.TITLE));
        heroText.addView(Theme.text(this, sub, Theme.Type.CAPTION), Theme.lp(Theme.WRAP, Theme.WRAP, dp(5)));
        heroRow.addView(heroText, new LinearLayout.LayoutParams(0, Theme.WRAP, 1));
        if (access) {
            ToggleView toggle = new ToggleView(this, visible);
            toggle.setListener(on -> {
                Prefs.setBubbleVisible(this, on);
                orb.animate().alpha(on ? 1f : 0.45f).setDuration(300).start();
                orb.setGlow(on ? 0.4f : 0f);
                if (on) orb.ripple();
                content.postDelayed(this::render, 380);
            });
            heroRow.addView(toggle);
        }
        hero.addView(heroRow);
        if (!access) {
            PillButton grant = new PillButton(this, "Grant access", PillButton.Kind.PRIMARY);
            grant.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
            hero.addView(grant, Theme.lp(Theme.MATCH, Theme.WRAP, dp(18)));
            TextView greyed = Theme.text(this, "Switch greyed out?", Theme.Type.LABEL);
            greyed.setGravity(Gravity.CENTER);
            greyed.setPadding(0, dp(14), 0, dp(2));
            greyed.setOnClickListener(v -> Sheets.restricted(this));
            hero.addView(greyed, Theme.lp(Theme.MATCH, Theme.WRAP));
        } else {
            PillButton hints = new PillButton(this, "Show me where to place each piece", PillButton.Kind.PRIMARY, R.drawable.ic_bulb, false);
            hints.setOnClickListener(v -> start(BlastPlayer.Mode.HINT));
            hero.addView(hints, Theme.lp(Theme.MATCH, Theme.WRAP, dp(18)));
            PillButton play = new PillButton(this, "Play it for me", PillButton.Kind.SECONDARY, R.drawable.ic_bot, true);
            play.setOnClickListener(v -> start(BlastPlayer.Mode.AUTO));
            hero.addView(play, Theme.lp(Theme.MATCH, Theme.WRAP, dp(8)));
        }
        add(hero, 20, step++);

        // ---- Block Blast settings
        add(Rows.section(this, "Auto-play"), 30, step++);
        LinearLayout blast = Rows.group(this);
        ToggleView auto = new ToggleView(this, Prefs.blastAutoStart(this));
        auto.setListener(on -> Prefs.setBlastAutoStart(this, on));
        Rows.add(blast, Rows.row(this, R.drawable.ic_sparkles, "Start by itself",
                "Play as soon as Block Blast opens", auto, null));
        SegmentedView speed = new SegmentedView(this, new String[]{"Calm", "Normal", "Fast"}, Prefs.blastSpeed(this));
        speed.setLayoutParams(new LinearLayout.LayoutParams(dp(190), Theme.WRAP));
        speed.setListener(i -> Prefs.setBlastSpeed(this, i));
        Rows.add(blast, Rows.row(this, R.drawable.ic_replay, "Speed", null, speed, null));
        ToggleView rec = new ToggleView(this, Prefs.blastRecord(this));
        rec.setListener(on -> Prefs.setBlastRecord(this, on));
        Rows.add(blast, Rows.row(this, R.drawable.ic_maximize, "Record auto-play",
                "Saves what it sees on each move to Downloads/BlastBot, to send for bug reports", rec, null));
        Rows.add(blast, Rows.row(this, R.drawable.ic_trash, "Reset board setup",
                "Forget the lined-up board", Rows.value(this, null), () -> {
                    Prefs.resetBlast(this);
                    Snack.show(this, "Board setup reset", R.drawable.ic_check);
                }));
        add(blast, 10, step++);

        // ---- how to
        add(Rows.section(this, "How it works"), 30, step++);
        LinearLayout how = Rows.group(this);
        Rows.add(how, Rows.row(this, R.drawable.ic_circle_dot, "Tap the bubble",
                "Guide, Auto-play, line up the board", null, null));
        Rows.add(how, Rows.row(this, R.drawable.ic_hand, "Hold the bubble", "Start the guide: it lights up each piece and where it goes", null, null));
        Rows.add(how, Rows.row(this, R.drawable.ic_maximize, "Can't find the board?",
                "In the game, tap the bubble → Board and drag the frame onto it", null, null));
        Rows.add(how, Rows.row(this, R.drawable.ic_x, "Stop any time", "Tap ✕ on the pill at the top", null, null));
        add(how, 10, step++);

        // ---- appearance and bubble
        add(Rows.section(this, "Look"), 30, step++);
        LinearLayout look = Rows.group(this);
        Palette pal = Palette.get(Prefs.theme(this));
        LinearLayout themeValue = new LinearLayout(this);
        themeValue.setOrientation(LinearLayout.HORIZONTAL);
        themeValue.setGravity(Gravity.CENTER_VERTICAL);
        View sw = new View(this);
        android.graphics.drawable.GradientDrawable sg = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR, new int[]{pal.light, pal.base, pal.dark});
        sg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        sw.setBackground(sg);
        LinearLayout.LayoutParams swp = new LinearLayout.LayoutParams(dp(18), dp(18));
        swp.rightMargin = dp(8);
        themeValue.addView(sw, swp);
        themeValue.addView(Rows.value(this, pal.name));
        Rows.add(look, Rows.row(this, R.drawable.ic_sparkles, "Theme color", null, themeValue,
                () -> Sheets.themePicker(this, this::recreate)));
        SegmentedView size = new SegmentedView(this, new String[]{"S", "M", "L"}, Prefs.bubbleSize(this));
        size.setLayoutParams(new LinearLayout.LayoutParams(dp(138), Theme.WRAP));
        size.setListener(i -> Prefs.setBubbleSize(this, i));
        Rows.add(look, Rows.row(this, R.drawable.ic_circle_dot, "Bubble size", null, size, null));
        ToggleView hap = new ToggleView(this, Prefs.haptics(this));
        hap.setListener(on -> Prefs.setHaptics(this, on));
        Rows.add(look, Rows.row(this, R.drawable.ic_vibrate, "Haptics", null, hap, null));
        Rows.add(look, Rows.row(this, R.drawable.ic_shield, "Accessibility", access ? "On" : "Off",
                Rows.value(this, null), () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));
        Rows.add(look, Rows.row(this, R.drawable.ic_replay, "Replay intro", null, Rows.value(this, null), () -> {
            startActivity(new Intent(this, OnboardingActivity.class).putExtra(OnboardingActivity.EXTRA_REPLAY, true));
            overridePendingTransition(R.anim.fade_in, R.anim.fade_out);
        }));
        add(look, 10, step++);

        TextView foot = Theme.text(this, APP_NAME + " · Version " + versionName() + " · Not made by or affiliated with the makers of Block Blast", Theme.Type.LABEL);
        foot.setTextColor(Theme.TEXT_3);
        foot.setGravity(Gravity.CENTER);
        add(foot, 30, step);
        firstRender = false;
    }

    private void start(BlastPlayer.Mode m) {
        BubbleService s = BubbleService.instance;
        if (s == null) {
            Snack.show(this, "Turn on Accessibility for " + APP_NAME + " first", R.drawable.ic_alert);
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        if (!BlastPlayer.gameInstalled(this)) {
            Snack.show(this, "Install Block Blast first", R.drawable.ic_alert);
            return;
        }
        if (!Prefs.bubbleVisible(this)) Prefs.setBubbleVisible(this, true);
        s.startBlast(m);
    }

    private void add(View v, int topDp, int index) {
        content.addView(v, Theme.lp(Theme.MATCH, Theme.WRAP, dp(topDp)));
        if (firstRender) Theme.enter(v, 40L * Math.min(index, 8));
    }

    private int dp(float v) {
        return Theme.dp(this, v);
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }
}
