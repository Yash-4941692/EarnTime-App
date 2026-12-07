package com.earntime.app;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class MainActivity extends Activity {
    private EarnTimeStore store;
    private boolean showingApps;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private TextView balanceValue;
    private TextView todayValue;
    private TextView streakValue;
    private TextView xpValue;
    private TextView categoryBalanceValue;
    private final Runnable uiTicker = new Runnable() {
        @Override public void run() {
            updateLiveValues();
            uiHandler.postDelayed(this, 1000L);
        }
    };
    private final int navy = Color.rgb(13, 20, 36);
    private final int card = Color.rgb(25, 36, 57);
    private final int muted = Color.rgb(179, 193, 215);
    private final int accent = Color.rgb(117, 225, 181);

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        store = new EarnTimeStore(this);
        render();
    }

    @Override protected void onResume() {
        super.onResume();
        if (store != null) render();
        uiHandler.removeCallbacks(uiTicker);
        uiHandler.post(uiTicker);
    }

    @Override protected void onPause() {
        uiHandler.removeCallbacks(uiTicker);
        super.onPause();
    }

    private void render() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(22), dp(24), dp(22), dp(32));
        page.setBackgroundColor(navy);
        scroll.addView(page);
        setContentView(scroll);
        getWindow().setStatusBarColor(navy);
        getWindow().setNavigationBarColor(navy);
        getWindow().getDecorView().setSystemUiVisibility(0);

        LinearLayout brand = new LinearLayout(this);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        ImageView brandIcon = new ImageView(this);
        brandIcon.setImageResource(R.mipmap.ic_launcher);
        brand.addView(brandIcon, new LinearLayout.LayoutParams(dp(52), dp(52)));
        LinearLayout brandText = new LinearLayout(this);
        brandText.setOrientation(LinearLayout.VERTICAL);
        brandText.setPadding(dp(12), 0, 0, 0);
        brandText.addView(text("EarnTime", 27, Color.WHITE, true));
        brandText.addView(text("Study a little. Earn your break.", 14, muted, false));
        brand.addView(brandText);
        LinearLayout.LayoutParams brandLp = matchWrap(); brandLp.bottomMargin = dp(18); page.addView(brand, brandLp);
        if (showingApps) renderApps(page); else renderDashboard(page);
    }

    private void renderDashboard(LinearLayout page) {
        LinearLayout balanceCard = panel();
        page.addView(balanceCard, matchWrap());
        balanceCard.addView(text("AVAILABLE SCREEN TIME", 12, muted, true));
        balanceValue = text(EarnTimeStore.formatDuration(store.balance()), 42, Color.WHITE, true);
        balanceCard.addView(balanceValue);
        balanceCard.addView(text("Study 60 minutes  →  earn 5 minutes", 14, accent, true));

        LinearLayout gameCard = panel();
        LinearLayout.LayoutParams gameLp = matchWrap(); gameLp.topMargin = dp(12); page.addView(gameCard, gameLp);
        gameCard.addView(text("YOUR STUDY JOURNEY", 12, muted, true));
        LinearLayout stats = new LinearLayout(this); stats.setOrientation(LinearLayout.HORIZONTAL);
        stats.setPadding(0, dp(12), 0, 0); gameCard.addView(stats);
        todayValue = statValue(EarnTimeStore.formatDuration(store.todayStudyMs()));
        streakValue = statValue(store.streak() + " days  🔥");
        xpValue = statValue(store.xp() + " XP · Lv " + (1 + store.xp() / 60));
        stats.addView(statColumn("TODAY", todayValue), new LinearLayout.LayoutParams(0, -2, 1f));
        stats.addView(statColumn("STREAK", streakValue), new LinearLayout.LayoutParams(0, -2, 1f));
        stats.addView(statColumn("XP / LEVEL", xpValue), new LinearLayout.LayoutParams(0, -2, 1f));

        LinearLayout access = panel();
        LinearLayout.LayoutParams accessLp = matchWrap(); accessLp.topMargin = dp(12); page.addView(access, accessLp);
        access.addView(text("SCREEN-TIME ACCESS", 12, muted, true));
        boolean enabled = isAccessibilityEnabled();
        access.addView(text(enabled ? "Protection is on" : "Turn on app monitoring", 18,
                enabled ? accent : Color.rgb(255, 193, 120), true));
        TextView explanation = text(enabled
                ? "EarnTime counts the foreground app. Only in YouTube, it checks UI labels to distinguish Home from Search; it never saves or sends screen text."
                : "Accessibility access lets EarnTime identify the foreground app, show blockers, and detect YouTube Home during study sessions.", 14, muted, false);
        explanation.setPadding(0, dp(8), 0, dp(12)); access.addView(explanation);
        Button permission = button(enabled ? "Accessibility settings" : "Enable screen-time access");
        permission.setOnClickListener(v -> showAccessDisclosure());
        access.addView(permission);

        Button rules = button("Set app categories");
        rules.setOnClickListener(v -> { showingApps = true; render(); });
        LinearLayout.LayoutParams ruleLp = matchWrap(); ruleLp.topMargin = dp(14); page.addView(rules, ruleLp);
        TextView policy = text("Unproductive apps use your balance and are covered at zero. Tightening rules is free; loosening an app rule after setup costs 10 minutes. Android cannot force-close another app, so EarnTime overlays the blocker instead.", 13, muted, false);
        policy.setPadding(dp(2), dp(16), dp(2), 0); page.addView(policy);
    }

    private LinearLayout statColumn(String label, TextView value) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(text(label, 10, muted, true));
        value.setPadding(0, dp(4), dp(5), 0);
        column.addView(value);
        return column;
    }

    private TextView statValue(String value) {
        TextView view = text(value, 13, Color.WHITE, true);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private void updateLiveValues() {
        if (store == null) return;
        if (balanceValue != null) balanceValue.setText(EarnTimeStore.formatDuration(store.balance()));
        if (categoryBalanceValue != null) categoryBalanceValue.setText("AVAILABLE: "
                + EarnTimeStore.formatDuration(store.balance()) + "     ·     RULE LOOSENING: 10 min");
        if (todayValue != null) todayValue.setText(EarnTimeStore.formatDuration(store.todayStudyMs()));
        if (streakValue != null) streakValue.setText(store.streak() + " days  🔥");
        if (xpValue != null) xpValue.setText(store.xp() + " XP · Lv " + (1 + store.xp() / 60));
    }

    private void renderApps(LinearLayout page) {
        Button back = button("‹  Back to dashboard");
        back.setOnClickListener(v -> { showingApps = false; render(); }); page.addView(back);
        TextView heading = text("App categories", 24, Color.WHITE, true);
        heading.setPadding(0, dp(20), 0, dp(5)); page.addView(heading);
        TextView help = text("Tap a category to cycle through Productive, Unproductive, Half-unproductive, and Unmentioned. Half-unproductive apps ask once per visit; the choice stays while you navigate inside the app.", 14, muted, false);
        help.setPadding(0, 0, 0, dp(12)); page.addView(help);
        LinearLayout balanceStrip = panel();
        LinearLayout.LayoutParams balanceLp = matchWrap(); balanceLp.bottomMargin = dp(12); page.addView(balanceStrip, balanceLp);
        categoryBalanceValue = text("AVAILABLE: " + EarnTimeStore.formatDuration(store.balance())
                + "     ·     RULE LOOSENING: 10 min", 13, accent, true);
        balanceStrip.addView(categoryBalanceValue);
        if (!store.setupComplete()) {
            LinearLayout setupCard = panel(); page.addView(setupCard, matchWrap());
            setupCard.addView(text("First-time setup: choose app rules now. Initial rules are free. Later changes that loosen a rule cost 10 minutes; tightening stays free.", 14, Color.WHITE, false));
            Button finish = button("Finish first configuration");
            LinearLayout.LayoutParams finishLp = matchWrap(); finishLp.topMargin = dp(8); setupCard.addView(finish, finishLp);
            finish.setOnClickListener(v -> {
                store.finishSetup();
                Toast.makeText(this, "Setup saved. Future rule loosening costs 10 minutes.", Toast.LENGTH_LONG).show();
                render();
            });
        }

        EditText searchApps = new EditText(this);
        searchApps.setSingleLine(true); searchApps.setTextColor(Color.WHITE);
        searchApps.setHintTextColor(muted); searchApps.setHint("Search installed apps");
        searchApps.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable searchBackground = new GradientDrawable();
        searchBackground.setColor(card); searchBackground.setCornerRadius(dp(14));
        searchBackground.setStroke(dp(1), Color.rgb(43, 58, 81));
        searchApps.setBackground(searchBackground);
        page.addView(searchApps, matchWrap());

        LinearLayout rows = new LinearLayout(this); rows.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rowsLp = matchWrap(); rowsLp.topMargin = dp(12); page.addView(rows, rowsLp);
        for (ApplicationInfo info : getLaunchableApps()) {
            String pkg = info.packageName;
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL); row.setPadding(dp(12), dp(8), dp(8), dp(8));
            GradientDrawable rowBackground = new GradientDrawable();
            rowBackground.setColor(card); rowBackground.setCornerRadius(dp(15));
            rowBackground.setStroke(dp(1), Color.rgb(43, 58, 81));
            row.setBackground(rowBackground);
            String appLabel = String.valueOf(getPackageManager().getApplicationLabel(info));
            row.setTag((appLabel + " " + pkg).toLowerCase(java.util.Locale.ROOT));
            LinearLayout.LayoutParams lp = matchWrap(); lp.bottomMargin = dp(7); rows.addView(row, lp);
            ImageView appIcon = new ImageView(this);
            try { appIcon.setImageDrawable(getPackageManager().getApplicationIcon(info)); }
            catch (PackageManager.NameNotFoundException ignored) { appIcon.setImageResource(R.drawable.ic_app_placeholder); }
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(42), dp(42));
            iconLp.rightMargin = dp(10); row.addView(appIcon, iconLp);
            TextView name = text(appLabel, 15, Color.WHITE, true);
            row.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));
            Button category = button(categoryLabel(store.category(pkg)));
            category.setTextSize(10); category.setMinHeight(dp(44)); category.setMinWidth(dp(112));
            category.setMaxLines(2);
            category.setOnClickListener(v -> {
                String old = store.category(pkg);
                String next = nextCategory(old);
                if (!store.changeCategory(pkg, next)) {
                    Toast.makeText(this, "Need 10 available minutes to loosen this rule. Tighten another rule or study to earn more.", Toast.LENGTH_LONG).show();
                    return;
                }
                category.setText(categoryLabel(next));
                if (categoryBalanceValue != null) categoryBalanceValue.setText("AVAILABLE: "
                        + EarnTimeStore.formatDuration(store.balance()) + "     ·     RULE LOOSENING: 10 min");
                if (store.setupComplete() && permissiveness(next) > permissiveness(old)) {
                    Toast.makeText(this, "Rule loosened · 10 minutes spent", Toast.LENGTH_SHORT).show();
                }
            });
            row.addView(category);
        }
        TextView noMatches = text("No matching apps found.", 14, muted, false);
        noMatches.setPadding(dp(12), dp(12), dp(12), dp(12));
        rows.addView(noMatches);
        noMatches.setVisibility(rows.getChildCount() == 1 ? View.VISIBLE : View.GONE);
        searchApps.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                String query = s.toString().trim().toLowerCase(java.util.Locale.ROOT);
                boolean anyVisible = false;
                for (int i = 0; i < rows.getChildCount() - 1; i++) {
                    View child = rows.getChildAt(i);
                    Object tag = child.getTag();
                    boolean matches = tag != null && (query.isEmpty() || tag.toString().contains(query));
                    child.setVisibility(matches ? View.VISIBLE : View.GONE);
                    anyVisible |= matches;
                }
                noMatches.setVisibility(anyVisible ? View.GONE : View.VISIBLE);
            }
            @Override public void afterTextChanged(Editable s) { }
        });
    }

    private String nextCategory(String current) {
        if (EarnTimeStore.PRODUCTIVE.equals(current)) return EarnTimeStore.UNPRODUCTIVE;
        if (EarnTimeStore.UNPRODUCTIVE.equals(current)) return EarnTimeStore.HALF;
        if (EarnTimeStore.HALF.equals(current)) return EarnTimeStore.UNMENTIONED;
        return EarnTimeStore.PRODUCTIVE;
    }

    private int permissiveness(String category) {
        if (EarnTimeStore.UNPRODUCTIVE.equals(category)) return 0;
        if (EarnTimeStore.HALF.equals(category)) return 1;
        if (EarnTimeStore.PRODUCTIVE.equals(category)) return 2;
        return 3;
    }

    private String categoryLabel(String category) {
        if (EarnTimeStore.PRODUCTIVE.equals(category)) return "Productive";
        if (EarnTimeStore.UNPRODUCTIVE.equals(category)) return "Unproductive";
        if (EarnTimeStore.HALF.equals(category)) return "Half-unproductive";
        return "Unmentioned";
    }

    private List<ApplicationInfo> getLaunchableApps() {
        List<ApplicationInfo> result = new ArrayList<>();
        PackageManager pm = getPackageManager();
        for (ApplicationInfo info : pm.getInstalledApplications(PackageManager.GET_META_DATA)) {
            if (!info.packageName.equals(getPackageName()) && pm.getLaunchIntentForPackage(info.packageName) != null) result.add(info);
        }
        Collections.sort(result, new Comparator<ApplicationInfo>() {
            @Override public int compare(ApplicationInfo a, ApplicationInfo b) {
                return String.valueOf(pm.getApplicationLabel(a)).compareToIgnoreCase(String.valueOf(pm.getApplicationLabel(b)));
            }
        });
        return result;
    }

    private boolean isAccessibilityEnabled() {
        AccessibilityManager manager = (AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE);
        if (manager == null) return false;
        List<AccessibilityServiceInfo> services = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
        for (AccessibilityServiceInfo service : services) {
            if (service.getId() != null && service.getId().contains(getPackageName())) return true;
        }
        return false;
    }

    private void showAccessDisclosure() {
        new AlertDialog.Builder(this)
                .setTitle("Why EarnTime needs Accessibility")
                .setMessage("EarnTime uses the service to detect the foreground app and draw a blocker when earned time runs out. In YouTube only, it checks accessibility labels and view IDs to recognize Home and send you to Search. EarnTime does not collect passwords, capture screenshots, save page text, or send data off this device. Android displays a system permission warning for Accessibility, and Play Protect may separately warn about sideloaded apps. EarnTime cannot bypass Play Protect; do not disable it globally.")
                .setPositiveButton("Continue to Android Settings", (dialog, which) ->
                        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private LinearLayout panel() {
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable background = new GradientDrawable();
        background.setColor(card); background.setCornerRadius(dp(18));
        background.setStroke(dp(1), Color.rgb(43, 58, 81));
        box.setBackground(background);
        return box;
    }
    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setTextColor(color);
        if (bold) view.setTypeface(null, Typeface.BOLD); return view;
    }
    private Button button(String label) {
        Button button = new Button(this); button.setText(label); button.setAllCaps(false);
        button.setTextColor(navy); button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(accent)); return button;
    }
    private LinearLayout.LayoutParams matchWrap() { return new LinearLayout.LayoutParams(-1, -2); }
    private int dp(int value) { return (int) (value * getResources().getDisplayMetrics().density + 0.5f); }
}
