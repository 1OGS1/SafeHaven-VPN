package ru.myvpn.client;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.*;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int BACKGROUND = 0xFF102633;
    private static final int PANEL = 0xFF193746;
    private static final int FIELD = 0xFF152E3E;
    private static final int BORDER = 0xFF416575;
    private static final int TEXT = 0xFFF4FCFA;
    private static final int MUTED = 0xFFBED5DD;
    private static final int AQUA = 0xFF77F0DC;
    private static final int INK = 0xFF102A30;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private SharedPreferences preferences;
    private ScrollView screen;
    private LinearLayout routeCard, loginFields;
    private EditText api, email, code;
    private Button send, signIn, signOut, pick, connect;
    private Spinner mode;
    private TextView apps, balance, status, authStatus, phaseLabel, accountTitle, accountEmail;
    private boolean busy;
    private String token;
    private Set<String> selected;
    private final Runnable render = new Runnable() {
        @Override public void run() {
            TunnelService.State current = TunnelService.state;
            if (token != null && preferences.getString("token", null) == null) {
                token = null;
                balance.setText("");
            }
            if (!busy && current.message() != null) showText(status, current.message());
            if (token != null && current.balance() != null) showText(balance, current.balance());
            updateButtons();
            main.postDelayed(this, 700);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        preferences = getSharedPreferences("account", MODE_PRIVATE);
        token = preferences.getString("token", null);
        selected = new HashSet<>(preferences.getStringSet("apps", Set.of()));

        ScrollView scroll = new ScrollView(this);
        screen = scroll;
        scroll.setBackgroundColor(BACKGROUND);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        var column = vertical();
        var frame = new FrameLayout(this);
        frame.addView(column, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        frame.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int width = Math.min(right - left, dp(520));
            if (width > 0 && column.getLayoutParams().width != width) {
                var params = column.getLayoutParams();
                params.width = width;
                column.setLayoutParams(params);
            }
        });
        scroll.addView(frame);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int bottom = Math.max(bars.bottom, insets.getInsets(WindowInsets.Type.ime()).bottom);
            scroll.setPadding(dp(20) + bars.left, dp(22) + bars.top, dp(20) + bars.right, dp(24) + bottom);
            return insets;
        });
        setContentView(scroll);

        var hero = card(column, 0);
        var waters = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
            new int[]{0xFF285D72, 0xFF1B4051});
        waters.setCornerRadius(dp(26));
        waters.setStroke(dp(1), BORDER);
        hero.setBackground(waters);
        var identity = new LinearLayout(this);
        identity.setGravity(Gravity.CENTER_VERTICAL);
        hero.addView(identity, new LinearLayout.LayoutParams(-1, -2));
        var logo = new ImageView(this);
        logo.setImageResource(R.drawable.safehaven_logo);
        logo.setBackground(surface(getColor(R.color.launcher_background), 0, 19));
        logo.setClipToOutline(true);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        identity.addView(logo, new LinearLayout.LayoutParams(dp(66), dp(66)));
        var title = label(getString(R.string.app_name), 24, TEXT, "sans-serif-medium");
        var titleLayout = new LinearLayout.LayoutParams(0, -2, 1);
        titleLayout.setMarginStart(dp(14));
        identity.addView(title, titleLayout);
        phaseLabel = label("", 14, MUTED, "sans-serif-medium");
        phaseLabel.setPadding(dp(12), dp(6), dp(12), dp(6));
        add(hero, phaseLabel, 18, -2);
        status = label("", 15, TEXT, "sans-serif");
        status.setTextIsSelectable(true);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(hero, status, 10, -1);
        connect = button(hero, "Подключить", true, 16, this::connect);
        balance = label("", 14, MUTED, "sans-serif");
        add(hero, balance, 12, -1);

        routeCard = card(column, 14);
        add(routeCard, label("Приложения", 19, TEXT, "sans-serif-medium"), 0, -1);
        mode = new Spinner(this);
        mode.setContentDescription("Какие приложения использовать через VPN");
        mode.setMinimumHeight(dp(48));
        var styles = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
            new String[]{"Только выбранные через VPN", "Все через VPN, кроме выбранных", "Все приложения через VPN"});
        styles.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        mode.setAdapter(styles);
        mode.setSelection(preferences.getInt("mode", 1));
        add(routeCard, mode, 8, -1);
        pick = button(routeCard, "Выбрать приложения", false, 8, this::chooseApps);
        apps = label("", 14, MUTED, "sans-serif");
        add(routeCard, apps, 8, -1);
        mode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) { updateCount(); }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        updateCount();

        var accountCard = card(column, 14);
        accountTitle = label("Вход по почте", 19, TEXT, "sans-serif-medium");
        add(accountCard, accountTitle, 0, -1);
        accountEmail = label("", 15, MUTED, "sans-serif");
        add(accountCard, accountEmail, 8, -1);
        signOut = button(accountCard, "Выйти из аккаунта", false, 12, this::signOut);
        loginFields = vertical();
        add(accountCard, loginFields, 0, -1);
        email = field(loginFields, "Электронная почта", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        send = button(loginFields, "Отправить код", false, 10, this::sendCode);
        code = field(loginFields, "Код из письма", InputType.TYPE_CLASS_NUMBER);
        signIn = button(loginFields, "Войти", true, 10, this::signIn);
        authStatus = label("", 14, MUTED, "sans-serif");
        authStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(loginFields, authStatus, 10, -1);
        button(loginFields, "Настройки сервера", false, 12, () -> {
            api.setVisibility(api.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
        });
        api = field(loginFields, "Адрес сервера", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        api.setVisibility(View.GONE);
        api.setText(preferences.getString("api", "https://safe-haven-vpn.online:2053"));
        email.setText(preferences.getString("email", ""));
        updateButtons();
        if (token != null && !TunnelService.isRunning()) refresh();
    }

    @Override protected void onStart() {
        super.onStart();
        main.post(render);
    }

    @Override protected void onStop() {
        main.removeCallbacks(render);
        super.onStop();
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private LinearLayout vertical() {
        var layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private void add(LinearLayout parent, View view, int gap, int width) {
        var params = new LinearLayout.LayoutParams(width, -2);
        params.topMargin = dp(gap);
        parent.addView(view, params);
    }

    private LinearLayout card(LinearLayout parent, int gap) {
        var panel = vertical();
        panel.setBackground(surface(PANEL, BORDER, 24));
        panel.setPadding(dp(18), dp(18), dp(18), dp(18));
        add(parent, panel, gap, -1);
        return panel;
    }

    private GradientDrawable surface(int fill, int stroke, int radius) {
        var shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        if (stroke != 0) shape.setStroke(dp(1), stroke);
        return shape;
    }

    private TextView label(String title, int size, int color, String font) {
        TextView view = new TextView(this);
        view.setText(title);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(Typeface.create(font, Typeface.NORMAL));
        return view;
    }

    private EditText field(LinearLayout parent, String hint, int type) {
        EditText view = new EditText(this);
        view.setSingleLine(true);
        view.setHint(hint);
        view.setInputType(type);
        view.setTextColor(TEXT);
        view.setHintTextColor(MUTED);
        view.setTextSize(16);
        view.setMinHeight(dp(52));
        view.setPadding(dp(14), dp(10), dp(14), dp(10));
        var field = new StateListDrawable();
        field.addState(new int[]{android.R.attr.state_focused}, surface(FIELD, AQUA, 14));
        field.addState(new int[0], surface(FIELD, BORDER, 14));
        view.setBackground(field);
        add(parent, view, 12, -1);
        return view;
    }

    private Button button(LinearLayout parent, String title, boolean primary, int gap, Runnable action) {
        Button view = new Button(this);
        view.setText(title);
        view.setAllCaps(false);
        view.setTextSize(15);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setLetterSpacing(0);
        view.setMinHeight(dp(primary ? 54 : 48));
        view.setPadding(dp(12), dp(10), dp(12), dp(10));
        view.setStateListAnimator(null);
        var states = new int[][]{{-android.R.attr.state_enabled}, new int[0]};
        view.setTextColor(new ColorStateList(states, new int[]{MUTED, primary ? INK : TEXT}));
        var fills = new StateListDrawable();
        fills.addState(states[0], surface(FIELD, BORDER, 15));
        fills.addState(states[1], surface(primary ? AQUA : 0xFF265064, primary ? 0 : BORDER, 15));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x30102A30 : 0x35FFFFFF), fills, null));
        view.setOnClickListener(ignored -> action.run());
        add(parent, view, gap, -1);
        return view;
    }

    private static void showText(TextView view, CharSequence value) {
        if (!TextUtils.equals(view.getText(), value)) view.setText(value);
    }

    private void updateButtons() {
        boolean signedIn = token != null;
        TunnelService.Phase phase = TunnelService.state.phase();
        boolean idle = phase == TunnelService.Phase.IDLE;
        api.setEnabled(!busy && !signedIn);
        email.setEnabled(!busy && !signedIn);
        code.setEnabled(!busy && !signedIn);
        send.setEnabled(!busy && !signedIn);
        signIn.setEnabled(!busy && !signedIn);
        loginFields.setVisibility(signedIn ? View.GONE : View.VISIBLE);
        signOut.setVisibility(signedIn ? View.VISIBLE : View.GONE);
        signOut.setEnabled(!busy);
        accountEmail.setVisibility(signedIn ? View.VISIBLE : View.GONE);
        showText(accountEmail, email.getText());
        showText(accountTitle, signedIn ? "Аккаунт" : "Вход по почте");
        authStatus.setVisibility(TextUtils.isEmpty(authStatus.getText()) ? View.GONE : View.VISIBLE);
        status.setVisibility(signedIn && !TextUtils.isEmpty(status.getText()) ? View.VISIBLE : View.GONE);
        balance.setVisibility(signedIn && !TextUtils.isEmpty(balance.getText()) ? View.VISIBLE : View.GONE);
        routeCard.setVisibility(signedIn ? View.VISIBLE : View.GONE);
        mode.setEnabled(!busy && idle);
        pick.setEnabled(!busy && idle);
        connect.setVisibility(signedIn || !idle ? View.VISIBLE : View.GONE);
        connect.setEnabled(phase == TunnelService.Phase.CONNECTING || phase == TunnelService.Phase.CONNECTED
            || idle && !busy && signedIn);
        showText(connect, switch (phase) {
            case IDLE -> "Подключить";
            case CONNECTING -> "Отменить подключение";
            case CONNECTED -> "Отключить";
            case STOPPING -> "Отключаю…";
        });
        showText(phaseLabel, switch (phase) {
            case IDLE -> signedIn ? "VPN выключен" : "Вход не выполнен";
            case CONNECTING -> "Подключение";
            case CONNECTED -> "Туннель включён";
            case STOPPING -> "Отключение";
        });
        int phaseColor = switch (phase) {
            case IDLE -> MUTED;
            case CONNECTED -> AQUA;
            case CONNECTING, STOPPING -> 0xFFFFD99C;
        };
        if (phaseLabel.getBackground() == null || phaseLabel.getCurrentTextColor() != phaseColor) {
            phaseLabel.setTextColor(phaseColor);
            phaseLabel.setBackground(surface(FIELD, BORDER, 30));
        }
    }

    private void updateCount() {
        boolean fullTunnel = mode.getSelectedItemPosition() == 2;
        pick.setVisibility(fullTunnel ? View.GONE : View.VISIBLE);
        apps.setVisibility(fullTunnel ? View.GONE : View.VISIBLE);
        boolean allowlist = mode.getSelectedItemPosition() == 0;
        pick.setText(allowlist ? "Выбрать приложения для VPN" : "Исключить приложения из VPN");
        apps.setText((allowlist ? "Через VPN: " : "В обход VPN: ") + selected.size());
    }

    private void chooseApps() {
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        var packages = new HashSet<String>();
        var installed = new ArrayList<AppItem>();
        var manager = getPackageManager();
        for (ResolveInfo app : manager.queryIntentActivities(launcher, 0)) {
            String packageName = app.activityInfo.packageName;
            if (packageName.equals(getPackageName()) || !packages.add(packageName)) continue;
            installed.add(new AppItem(packageName, app.loadLabel(manager).toString(), app));
        }
        var collator = java.text.Collator.getInstance();
        installed.sort(Comparator.comparing(AppItem::label, collator).thenComparing(AppItem::packageName));
        Set<String> choices = new HashSet<>(selected);
        choices.retainAll(packages);

        var content = vertical();
        content.setPadding(dp(18), 0, dp(18), 0);
        content.setFocusableInTouchMode(true);
        EditText search = field(content, "Поиск приложений", InputType.TYPE_CLASS_TEXT);
        var filters = new RadioGroup(this);
        filters.setOrientation(LinearLayout.HORIZONTAL);
        add(content, filters, 10, -1);
        int all = addAppFilter(filters, "Все");
        int included = addAppFilter(filters, "Выбранные");
        addAppFilter(filters, "Не выбраны");
        filters.check(all);

        var results = new FrameLayout(this);
        int height = Math.min(dp(410), getWindowManager().getCurrentWindowMetrics().getBounds().height() / 2);
        var resultsLayout = new LinearLayout.LayoutParams(-1, height);
        resultsLayout.topMargin = dp(8);
        content.addView(results, resultsLayout);
        var list = new ListView(this);
        list.setDivider(null);
        results.addView(list, new FrameLayout.LayoutParams(-1, -1));
        var empty = label("Приложения не найдены", 15, MUTED, "sans-serif");
        empty.setGravity(Gravity.CENTER);
        results.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        list.setEmptyView(empty);
        var adapter = new AppListAdapter(installed, choices);
        list.setAdapter(adapter);

        Runnable updateResults = () -> {
            int choice = filters.getCheckedRadioButtonId();
            ChoiceFilter filter = choice == all ? ChoiceFilter.ALL
                : choice == included ? ChoiceFilter.SELECTED : ChoiceFilter.UNSELECTED;
            adapter.filter(search.getText().toString(), filter);
        };
        filters.setOnCheckedChangeListener((group, id) -> updateResults.run());
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) { updateResults.run(); }
            @Override public void afterTextChanged(Editable value) { }
        });
        list.setOnItemClickListener((parent, row, position, id) -> {
            String name = adapter.getItem(position).packageName();
            if (!choices.add(name)) choices.remove(name);
            updateResults.run();
        });
        updateResults.run();

        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(mode.getSelectedItemPosition() == 0
            ? "Приложения через VPN" : "Приложения в обход VPN")
            .setView(content)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить", (window, button) -> {
                selected = choices;
                preferences.edit().putStringSet("apps", new HashSet<>(choices)).apply();
                updateCount();
            })
            .create();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        dialog.show();
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            int keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom;
            int available = getWindowManager().getCurrentWindowMetrics().getBounds().height() - keyboard;
            int listHeight = Math.max(dp(96), Math.min(height, available - dp(235)));
            if (resultsLayout.height != listHeight) {
                resultsLayout.height = listHeight;
                results.setLayoutParams(resultsLayout);
            }
            return insets;
        });
        content.requestApplyInsets();
        content.requestFocus();
    }

    private int addAppFilter(RadioGroup filters, String title) {
        var chip = new RadioButton(this);
        chip.setId(View.generateViewId());
        chip.setText(title);
        chip.setTextSize(13);
        chip.setGravity(Gravity.CENTER);
        chip.setButtonDrawable((Drawable) null);
        chip.setMinWidth(0);
        chip.setMinHeight(dp(48));
        chip.setPadding(dp(4), dp(4), dp(4), dp(4));
        int[][] states = {{android.R.attr.state_checked}, new int[0]};
        chip.setTextColor(new ColorStateList(states, new int[]{INK, TEXT}));
        var fills = new StateListDrawable();
        fills.addState(states[0], surface(AQUA, 0, 14));
        fills.addState(states[1], surface(FIELD, BORDER, 14));
        chip.setBackground(new RippleDrawable(ColorStateList.valueOf(0x3386EFDB), fills, null));
        var params = new RadioGroup.LayoutParams(0, -2, 1);
        if (filters.getChildCount() > 0) params.setMarginStart(dp(6));
        filters.addView(chip, params);
        return chip.getId();
    }

    private record AppItem(String packageName, String label, ResolveInfo resolveInfo) { }
    private enum ChoiceFilter { ALL, SELECTED, UNSELECTED }

    private final class AppListAdapter extends BaseAdapter {
        private final List<AppItem> items;
        private final Set<String> choices;
        private final List<AppItem> visible = new ArrayList<>();
        private final LruCache<String, Drawable> icons = new LruCache<>(64);

        AppListAdapter(List<AppItem> items, Set<String> choices) {
            this.items = items;
            this.choices = choices;
        }

        void filter(String text, ChoiceFilter filter) {
            String query = text.trim().toLowerCase(Locale.ROOT);
            visible.clear();
            for (AppItem item : items) {
                boolean selected = choices.contains(item.packageName());
                if (filter == ChoiceFilter.SELECTED && !selected || filter == ChoiceFilter.UNSELECTED && selected) continue;
                if (item.label().toLowerCase(Locale.ROOT).contains(query)
                    || item.packageName().toLowerCase(Locale.ROOT).contains(query)) visible.add(item);
            }
            notifyDataSetChanged();
        }

        @Override public int getCount() { return visible.size(); }
        @Override public AppItem getItem(int position) { return visible.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            var row = (CheckedTextView) recycled;
            if (row == null) {
                row = (CheckedTextView) getLayoutInflater().inflate(android.R.layout.simple_list_item_multiple_choice, parent, false);
                row.setTextColor(TEXT);
                row.setTextSize(16);
                row.setMinHeight(dp(56));
                row.setPaddingRelative(dp(6), dp(8), dp(8), dp(8));
                row.setCompoundDrawablePadding(dp(12));
                row.setCheckMarkTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, new int[0]},
                    new int[]{AQUA, MUTED}));
            }
            AppItem app = getItem(position);
            Drawable icon = icons.get(app.packageName());
            if (icon == null) {
                icon = app.resolveInfo().loadIcon(getPackageManager());
                icon.setBounds(0, 0, dp(34), dp(34));
                icons.put(app.packageName(), icon);
            }
            row.setText(app.label());
            row.setCompoundDrawablesRelative(icon, null, null, null);
            row.setChecked(choices.contains(app.packageName()));
            return row;
        }
    }

    private interface Request { JSONObject run() throws Exception; }
    private interface Result { void show(JSONObject value) throws Exception; }

    private void run(Request request, Result result) {
        if (busy) return;
        busy = true;
        TunnelService.clearIdleMessage();
        TextView feedback = token == null ? authStatus : status;
        feedback.setText("Проверяю…");
        updateButtons();
        worker.execute(() -> {
            try {
                JSONObject response = request.run();
                main.post(() -> {
                    if (isDestroyed()) return;
                    busy = false;
                    try { result.show(response); }
                    catch (Exception error) { feedback.setText("Не удалось обработать ответ сервера."); }
                    updateButtons();
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    busy = false;
                    if (error instanceof AccountApi.Failure failure && failure.status == 401) clearSession();
                    (token == null ? authStatus : feedback).setText(error instanceof AccountApi.Failure
                        ? error.getMessage() : "Не удалось подключиться к серверу.");
                    updateButtons();
                });
            }
        });
    }

    private void sendCode() {
        String host = api.getText().toString(), address = email.getText().toString();
        run(() -> AccountApi.call(host, "/v1/auth/code", AccountApi.json("email", address), null),
            result -> { authStatus.setText("Код отправлен."); code.requestFocus(); });
    }

    private void signIn() {
        String host = api.getText().toString(), address = email.getText().toString(), digits = code.getText().toString();
        run(() -> AccountApi.call(host, "/v1/auth/verify", AccountApi.json("email", address, "code", digits), null),
            result -> {
                token = result.getString("token");
                email.setText(result.getString("email"));
                api.setText(AccountApi.address(host));
                preferences.edit().putString("token", token).putString("api", api.getText().toString())
                    .putString("email", email.getText().toString()).apply();
                code.setText("");
                var controller = getWindow().getInsetsController();
                if (controller != null) controller.hide(WindowInsets.Type.ime());
                screen.smoothScrollTo(0, 0);
                refresh();
            });
    }

    private void signOut() {
        String host = api.getText().toString(), session = token;
        clearSession();
        run(() -> AccountApi.call(host, "/v1/auth/logout", new JSONObject(), session),
            result -> authStatus.setText("Вы вышли из аккаунта."));
    }

    private void clearSession() {
        stopTunnel();
        token = null;
        preferences.edit().remove("token").apply();
        balance.setText("");
    }

    private void refresh() {
        String host = api.getText().toString(), session = token;
        run(() -> AccountApi.call(host, "/v1/access", null, session), result -> {
            balance.setText(AccountApi.balance(result));
            status.setText(switch (result.getString("state")) {
                case "exhausted" -> "Лимит исчерпан.";
                case "active" -> "Готов к подключению.";
                default -> "Доступ к VPN временно недоступен.";
            });
        });
    }

    private void connect() {
        if (TunnelService.isRunning()) {
            stopTunnel();
            return;
        }
        if (mode.getSelectedItemPosition() == 0 && selected.isEmpty()) {
            status.setText("Выбери хотя бы одно приложение.");
            return;
        }
        preferences.edit().putInt("mode", mode.getSelectedItemPosition()).apply();
        Intent permission = VpnService.prepare(this);
        if (permission == null) startTunnel();
        else startActivityForResult(permission, 21);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 21 && result == RESULT_OK) startTunnel();
    }

    private void startTunnel() {
        if (TunnelService.isRunning() || token == null) return;
        TunnelService.state = new TunnelService.State(TunnelService.Phase.CONNECTING, "Подключаю…", null);
        try {
            startForegroundService(new Intent(this, TunnelService.class).setAction(TunnelService.CONNECT));
        } catch (IllegalStateException | SecurityException error) {
            TunnelService.state = new TunnelService.State(TunnelService.Phase.IDLE, "Android не смог запустить VPN.", null);
        }
        updateButtons();
    }

    private void stopTunnel() {
        var phase = TunnelService.state.phase();
        if (phase == TunnelService.Phase.CONNECTING || phase == TunnelService.Phase.CONNECTED) {
            startService(new Intent(this, TunnelService.class).setAction(TunnelService.DISCONNECT));
        }
    }
}

