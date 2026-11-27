package tv.dumbtv.home;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;

/** Native TV home. Only the active page holds views and only the focused app holds a backdrop. */
final class Cinema extends FrameLayout {
    interface OpenItem {
        void open(Item item, boolean app);
    }

    private static final int INK = 0xFFF1F4FA;
    private static final int MUTED = 0xFFB8C2D1;
    private static final int GRID = 0xFF141923;
    private static final int CARD = 0xFF171D28;
    private static final int FOCUSED = 0xFF2A3444;
    private static final int BORDER = 0xFF354050;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final List<String> PRIORITY = Arrays.asList("com.nuvio.tv", "com.global.unitviptv",
            "com.netflix.ninja", "io.gh.reisxd.tizentube.cobalt", "com.amazon.firebat",
            "com.plexapp.android", "jp.or.nhk.nhkworld.tv", "tv.pluto.android", "com.limelight",
            "com.esaba.downloader");

    private final Home activity;
    private final Config cfg;
    private final ExecutorService io;
    private final Runnable systemSettings;
    private final OpenItem openItem;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final FrameLayout page;
    private final FrameLayout bar;
    private final View homeTab, appsTab, gear, underline;
    private final TextView clock;
    private final List<AppCard> cards = new ArrayList<>();
    private final List<View> actions = new ArrayList<>();
    private List<Item> catalog = new ArrayList<>(), inputs = new ArrayList<>();
    private FrameLayout modal;
    private View returnFocus;
    private ImageView backdrop, wordmark;
    private TextView appName;
    private String contextId, gridId, movingId;
    private List<String> draftOrder;
    private String loadedScene;
    private String pendingScene;
    private boolean allApps, active, rebuilding;
    private volatile int sceneGeneration;
    private final Runnable loadPending = this::loadScene;
    private final float unit;

    Cinema(Home context, Config cfg, ExecutorService io, Runnable systemSettings, OpenItem openItem) {
        super(context);
        activity = context;
        this.cfg = cfg;
        this.io = io;
        this.systemSettings = systemSettings;
        this.openItem = openItem;
        unit = getResources().getDisplayMetrics().widthPixels / 1920f;
        setBackgroundColor(GRID);
        setClipChildren(false);
        page = new FrameLayout(context);
        addView(page, new LayoutParams(MATCH, MATCH));
        bar = new FrameLayout(context);
        addView(bar, new LayoutParams(MATCH, px(112)));
        homeTab = tab(R.string.cinema_home, 83, 99, () -> show(false, true));
        appsTab = tab(R.string.cinema_apps, 202, 205, () -> show(true, true));
        underline = new View(context);
        underline.setBackground(shape(INK, 2, Color.TRANSPARENT));
        bar.addView(underline);
        FrameLayout pill = new FrameLayout(context);
        pill.setBackground(shape(0x0DFFFFFF, 26, 0x1FFFFFFF));
        LayoutParams status = at(194, 52, 0, 38);
        status.gravity = Gravity.TOP | Gravity.RIGHT;
        status.rightMargin = px(94);
        bar.addView(pill, status);
        gear = new Glyph("gear");
        gear.setId(View.generateViewId());
        gear.setContentDescription(context.getString(R.string.settings));
        gear.setFocusableInTouchMode(true);
        gear.setOnClickListener(v -> quick());
        gear.setOnFocusChangeListener((v, has) -> v.setBackground(has
                ? shape(0x25FFFFFF, 20, INK) : null));
        pill.addView(gear, at(40, 40, 11, 6));
        View divider = new View(context);
        divider.setBackgroundColor(0x23FFFFFF);
        pill.addView(divider, at(1, 26, 59, 13));
        clock = label(33, INK, false);
        clock.setGravity(Gravity.CENTER);
        clock.setFontFeatureSettings("tnum");
        pill.addView(clock, at(127, 52, 62, 0));
    }

    void catalog(List<Item> apps, List<Item> tvInputs) {
        catalog = apps;
        inputs = tvInputs;
        if (active && modal == null) refresh();
    }

    void resume() {
        active = true;
        refresh();
        tick();
    }

    void pause() {
        active = false;
        stopMove(false);
        confirmView = null;
        closeModal();
        dropScene();
        page.removeAllViews();
        cards.clear();
        backdrop = null;
        wordmark = null;
        appName = null;
    }

    void home() {
        closeModal();
        stopMove(false);
        allApps = false;
        if (active) show(false, true);
    }

    void back() {
        if (modal != null) closeModal();
        else if (movingId != null) {
            stopMove(false);
            refresh();
        } else if (allApps) show(false, true);
        else focusContext();
    }

    void tick() {
        String mode = cfg.get(Config.CLOCK);
        boolean h24 = "24h".equals(mode) || "auto".equals(mode) && DateFormat.is24HourFormat(activity);
        clock.setText(DateFormat.format(h24 ? "HH:mm" : "h:mm", new Date()));
    }

    private void show(boolean grid, boolean intoPage) {
        allApps = grid;
        stopMove(false);
        refresh();
        if (intoPage) focusContext();
    }

    private void refresh() {
        View former = findFocus();
        rebuilding = true;
        dropScene();
        cards.clear();
        page.removeAllViews();
        backdrop = null;
        wordmark = null;
        appName = null;
        if (allApps) buildGrid();
        else buildHome();
        String title = activity.getString(allApps ? R.string.cinema_apps : R.string.cinema_home);
        Paint measure = ((TextView) (allApps ? appsTab : homeTab)).getPaint();
        int width = Math.round(measure.measureText(title));
        LayoutParams line = at(1, 3, allApps ? 215 : 96, 89);
        line.width = width;
        underline.setLayoutParams(line);
        homeTab.setSelected(!allApps);
        appsTab.setSelected(allApps);
        int id = former == null ? View.NO_ID : former.getId();
        View same = id == View.NO_ID ? null : findViewById(id);
        rebuilding = false;
        if (same != null) same.requestFocus();
        else focusContext();
        if (!allApps) queueScene(contextId);
    }

    private List<Item> favorites() {
        List<Item> chosen = Catalog.visible(cfg, Catalog.APPS, catalog);
        List<String> order = draftOrder != null ? draftOrder : cfg.list("cinema.order");
        if (order.isEmpty()) order = PRIORITY;
        final List<String> preferred = order;
        chosen.sort((a, b) -> Integer.compare(rank(preferred, a.id), rank(preferred, b.id)));
        return chosen;
    }

    private static int defaultPosition(String id) {
        return rank(PRIORITY, id);
    }

    private static int rank(List<String> order, String id) {
        int index = order.indexOf(id);
        return index < 0 ? order.size() : index;
    }

    private void buildHome() {
        backdrop = new ImageView(activity);
        backdrop.setScaleType(ImageView.ScaleType.CENTER_CROP);
        page.addView(backdrop, new LayoutParams(MATCH, MATCH));
        View gradient = new View(activity);
        gradient.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[] {0xAD080B11, 0x41080B11, 0x00080B11}));
        page.addView(gradient, new LayoutParams(MATCH, MATCH));
        View shade = new View(activity);
        shade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] {0x9D080B11, 0x00080B11, 0x00080B11, 0x60080B11}));
        page.addView(shade, new LayoutParams(MATCH, MATCH));
        wordmark = new ImageView(activity);
        wordmark.setScaleType(ImageView.ScaleType.FIT_START);
        page.addView(wordmark, at(450, 135, 96, 733));
        appName = label(60, INK, true);
        page.addView(appName, at(800, 100, 96, 759));

        HorizontalScrollView scroller = new HorizontalScrollView(activity);
        scroller.setHorizontalScrollBarEnabled(false);
        scroller.setFocusable(false);
        scroller.setOverScrollMode(OVER_SCROLL_NEVER);
        LinearLayout row = new LinearLayout(activity);
        row.setPadding(px(6), px(6), px(10), px(8));
        row.setClipChildren(false);
        scroller.addView(row);
        page.addView(scroller, at(1320, 110, 90, 125));
        for (Item item : favorites()) addCard(row, item, false, true, 167, 94, 21);
        if (cards.isEmpty()) contextId = null;
        else if (findCard(contextId) == null) contextId = cards.get(0).item.id;
    }

    private void buildGrid() {
        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(OVER_SCROLL_NEVER);
        scroll.setFocusable(false);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(px(96), px(23), px(88), px(40));
        scroll.addView(content);
        LayoutParams view = new LayoutParams(MATCH, MATCH);
        view.topMargin = px(119);
        page.addView(scroll, view);
        List<Item> media = new ArrayList<>(), tools = new ArrayList<>(), other = new ArrayList<>();
        for (Item item : catalog) {
            if (utility(item.id)) tools.add(item);
            else if (item.leanback || PRIORITY.contains(item.id)) media.add(item);
            else other.add(item);
        }
        media.sort((a, b) -> Integer.compare(defaultPosition(a.id), defaultPosition(b.id)));
        addGroup(content, R.string.cinema_video, media, true);
        addGroup(content, R.string.cinema_tools, tools, true);
        addGroup(content, R.string.cinema_other, other, true);
        if ("on".equals(cfg.get(Config.INPUTS))) {
            addGroup(content, R.string.row_inputs, Catalog.visible(cfg, Catalog.INPUTS, inputs), false);
        }
        for (int i = 0; i < cards.size(); i++) {
            AppCard card = cards.get(i);
            if (i > 0 && card.gridRow == cards.get(i - 1).gridRow) {
                AppCard previous = cards.get(i - 1);
                previous.setNextFocusRightId(card.getId());
                card.setNextFocusLeftId(previous.getId());
            }
        }
    }

    private static boolean utility(String id) {
        return id.equals("com.limelight") || id.equals("com.esaba.downloader")
                || id.equals("com.amazon.spiderpork") || id.equals("com.amazon.venezia")
                || id.contains("troubleshooting") || id.contains("filemanager");
    }

    private void addGroup(LinearLayout content, int title, List<Item> items, boolean app) {
        if (items.isEmpty()) return;
        TextView heading = label(31, INK, true);
        heading.setText(title);
        LinearLayout.LayoutParams headingSize = new LinearLayout.LayoutParams(MATCH, px(59));
        if (content.getChildCount() > 0) headingSize.topMargin = px(27);
        content.addView(heading, headingSize);
        for (int i = 0; i < items.size(); i += 6) {
            LinearLayout row = new LinearLayout(activity);
            LinearLayout.LayoutParams rowSize = new LinearLayout.LayoutParams(MATCH, px(146));
            rowSize.bottomMargin = px(19);
            content.addView(row, rowSize);
            for (int j = i; j < Math.min(i + 6, items.size()); j++) {
                AppCard card = addCard(row, items.get(j), true, app, 258, 146, 36);
                card.gridRow = content.getChildCount();
                card.gridColumn = j - i;
            }
        }
    }

    private AppCard addCard(LinearLayout row, Item item, boolean grid, boolean app, int width, int height, int gap) {
        AppCard card = new AppCard(item, grid, app);
        LinearLayout.LayoutParams sizing = new LinearLayout.LayoutParams(px(width), px(height));
        sizing.rightMargin = px(gap);
        row.addView(card, sizing);
        cards.add(card);
        return card;
    }

    private void queueScene(String id) {
        if (!active || allApps || backdrop == null || id != null && id.equals(pendingScene)) return;
        if (id != null && id.equals(loadedScene)) {
            if (pendingScene != null) {
                sceneGeneration++;
                pendingScene = null;
                ui.removeCallbacks(loadPending);
            }
            return;
        }
        sceneGeneration++;
        ui.removeCallbacks(loadPending);
        pendingScene = id;
        AppCard card = findCard(id);
        if (card == null) {
            dropScene();
            return;
        }
        appName.setText(Catalog.label(cfg, card.item));
        ui.postDelayed(loadPending, 85);
    }

    private void loadScene() {
        String id = pendingScene;
        int generation = sceneGeneration;
        if (id == null || backdrop == null) return;
        backdrop.animate().cancel();
        backdrop.setImageDrawable(null);
        wordmark.setImageDrawable(null);
        loadedScene = null;
        appName.setVisibility(VISIBLE);
        File fallback = cfg.wallpaper();
        io.execute(() -> {
            if (generation != sceneGeneration) return;
            Bitmap scene = read(id, "scene.jpg", 1920);
            if (scene == null) scene = decode(fallback, 1920);
            final Bitmap frame = scene;
            Bitmap logo = read(id, "logo.png", 560);
            ui.post(() -> {
                if (generation != sceneGeneration || !active || allApps || backdrop == null) {
                    if (frame != null) frame.recycle();
                    if (logo != null) logo.recycle();
                    return;
                }
                pendingScene = null;
                loadedScene = id;
                backdrop.setImageBitmap(frame);
                wordmark.setImageBitmap(logo);
                appName.setVisibility(logo == null ? VISIBLE : GONE);
                boolean animate = "on".equals(cfg.get(Config.CINEMA_FADE))
                        && Settings.Global.getFloat(activity.getContentResolver(),
                                "animator_duration_scale", 1f) != 0f;
                backdrop.setAlpha(animate ? 0f : 1f);
                if (animate) backdrop.animate().alpha(1f).setDuration(175).start();
            });
        });
    }

    private void dropScene() {
        sceneGeneration++;
        loadedScene = null;
        pendingScene = null;
        ui.removeCallbacks(loadPending);
        if (backdrop != null) {
            backdrop.animate().cancel();
            backdrop.setImageDrawable(null);
            backdrop.setAlpha(1f);
        }
        if (wordmark != null) wordmark.setImageDrawable(null);
    }

    private static File local(File folder, String id, String kind) {
        return new File(new File(folder, "cinema"), id + "-" + kind);
    }

    private static String assetPath(String id, String kind) {
        return "cinema/" + id + "-" + kind;
    }

    private Bitmap read(String id, String kind, int width) {
        Bitmap custom = decode(local(cfg.dir, id, kind), width);
        if (custom == null && cfg.mediaDir() != null) custom = decode(local(cfg.mediaDir(), id, kind), width);
        if (custom != null) return custom;
        try (InputStream stream = activity.getAssets().open(assetPath(id, kind))) {
            return BitmapFactory.decodeStream(stream);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static Bitmap decode(File file, int limit) {
        if (file == null || !file.isFile()) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream stream = new FileInputStream(file)) {
            BitmapFactory.decodeStream(stream, null, options);
        } catch (IOException ignored) {
            return null;
        }
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > limit) {
            options.inSampleSize *= 2;
        }
        options.inJustDecodeBounds = false;
        try (InputStream stream = new FileInputStream(file)) {
            return BitmapFactory.decodeStream(stream, null, options);
        } catch (IOException ignored) {
            return null;
        }
    }

    private View tab(int title, int x, int width, Runnable click) {
        TextView tab = label(28, INK, true);
        tab.setText(title);
        tab.setGravity(Gravity.CENTER_VERTICAL);
        tab.setPadding(px(13), 0, 0, 0);
        tab.setId(View.generateViewId());
        tab.setFocusableInTouchMode(true);
        tab.setOnClickListener(v -> click.run());
        tab.setOnFocusChangeListener((v, has) -> tab.setBackground(has
                ? shape(FOCUSED, 13, INK) : null));
        bar.addView(tab, at(width, 42, x, 42));
        return tab;
    }

    private void focusContext() {
        AppCard card = findCard(allApps ? gridId : contextId);
        if (card == null && !cards.isEmpty()) card = cards.get(0);
        if (card != null) card.requestFocus();
        else (allApps ? appsTab : homeTab).requestFocus();
    }

    private AppCard findCard(String id) {
        if (id == null) return null;
        for (AppCard card : cards) if (id.equals(card.item.id)) return card;
        return null;
    }

    private AppCard adjacentRow(AppCard from, int step) {
        int row = from.gridRow;
        int targetRow = step > 0 ? Integer.MAX_VALUE : Integer.MIN_VALUE;
        for (AppCard card : cards) {
            if (step > 0 && card.gridRow > row) targetRow = Math.min(targetRow, card.gridRow);
            if (step < 0 && card.gridRow < row) targetRow = Math.max(targetRow, card.gridRow);
        }
        AppCard closest = null;
        for (AppCard card : cards) {
            if (card.gridRow != targetRow) continue;
            if (closest == null || distance(from, card) < distance(from, closest)) closest = card;
        }
        return closest;
    }

    private static int distance(AppCard a, AppCard b) {
        return Math.abs(a.gridColumn - b.gridColumn);
    }

    private View confirmView;
    private boolean confirmHeld;

    boolean key(KeyEvent event) {
        View current = findFocus();
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (movingId != null) {
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    stopMove(true);
                    refresh();
                }
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                confirmHeld = false;
                confirmView = current instanceof AppCard ? current : null;
            }
            if (confirmView instanceof AppCard) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && (event.isLongPress()
                        || event.getEventTime() - event.getDownTime() >= android.view.ViewConfiguration.getLongPressTimeout())
                        && !confirmHeld) {
                    confirmHeld = true;
                    appMenu((AppCard) confirmView);
                }
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    if (!confirmHeld && !event.isCanceled() && current == confirmView) {
                        if (event.getEventTime() - event.getDownTime()
                                >= android.view.ViewConfiguration.getLongPressTimeout()) appMenu((AppCard) current);
                        else current.performClick();
                    }
                    confirmView = null;
                }
                return true;
            }
            return false;
        }
        if (code == KeyEvent.KEYCODE_MENU) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (modal != null) closeModal();
                else if (current instanceof AppCard) appMenu((AppCard) current);
                else quick();
            }
            return true;
        }
        if (code < KeyEvent.KEYCODE_DPAD_UP || code > KeyEvent.KEYCODE_DPAD_RIGHT) return false;
        if (event.getAction() != KeyEvent.ACTION_DOWN) return true;
        int step = code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1;
        if (modal != null) {
            int index = actions.indexOf(current);
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                actions.get(Math.max(0, Math.min(actions.size() - 1, index + step))).requestFocus();
            }
            return true;
        }
        if (movingId != null) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) shift(step);
            return true;
        }
        if (!(current instanceof AppCard)) {
            if (current == null || code == KeyEvent.KEYCODE_DPAD_DOWN) focusContext();
            if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (current == gear) appsTab.requestFocus();
                else if (current == appsTab) homeTab.requestFocus();
            }
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (current == homeTab) appsTab.requestFocus();
                else if (current == appsTab) gear.requestFocus();
            }
            return true;
        }
        AppCard card = (AppCard) current;
        if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
            AppCard next = allApps ? adjacentRow(card, step) : null;
            if (next != null) next.requestFocus();
            else if (step < 0) (allApps ? appsTab : homeTab).requestFocus();
        } else {
            int next = cards.indexOf(card) + step;
            if (next >= 0 && next < cards.size() && cards.get(next).gridRow == card.gridRow) {
                cards.get(next).requestFocus();
            }
        }
        return true;
    }

    private void quick() {
        if (modal != null || movingId != null) return;
        menu(gear, R.string.cinema_quick, new int[] {R.string.cinema_edit, R.string.cinema_preferences,
                R.string.cinema_system, R.string.cinema_amazon}, new String[] {"favorite", "sliders", "tv", "home"},
                new Runnable[] {() -> {
                    show(true, true);
                    View focus = findFocus();
                    if (focus instanceof AppCard) appMenu((AppCard) focus);
                }, () -> activity.startActivity(new Intent(activity, Options.class)),
                        systemSettings, () -> Guard.amazon(activity)});
    }

    private void appMenu(AppCard card) {
        if (modal != null || movingId != null || !card.app) return;
        boolean pinned = Catalog.shown(cfg, Catalog.APPS, card.item);
        Runnable toggle = () -> {
            Catalog.setShown(cfg, Catalog.APPS, card.item, !pinned);
            refresh();
        };
        Runnable info = () -> activity.showAppInfo(card.item);
        Runnable move = () -> {
            show(false, false);
            movingId = card.item.id;
            List<Item> order = favorites();
            draftOrder = new ArrayList<>();
            for (Item item : order) draftOrder.add(item.id);
            contextId = movingId;
            focusContext();
            AppCard moving = findCard(movingId);
            if (moving != null) moving.look(moving.isFocused());
        };
        if (pinned) {
            menu(card, Catalog.label(cfg, card.item), new int[] {R.string.cinema_remove, R.string.cinema_move,
                    R.string.tile_app_info}, new String[] {"favorite", "sliders", "tv"},
                    new Runnable[] {toggle, move, info});
        } else {
            menu(card, Catalog.label(cfg, card.item), new int[] {R.string.cinema_add, R.string.tile_app_info},
                    new String[] {"favorite", "tv"}, new Runnable[] {toggle, info});
        }
    }

    private void shift(int step) {
        int from = draftOrder.indexOf(movingId), to = from + step;
        if (from < 0 || to < 0 || to >= draftOrder.size()) return;
        draftOrder.add(to, draftOrder.remove(from));
        refresh();
    }

    private void stopMove(boolean save) {
        if (save && draftOrder != null) {
            List<String> order = new ArrayList<>(draftOrder);
            for (String id : cfg.list("cinema.order")) if (!order.contains(id)) order.add(id);
            cfg.setList("cinema.order", order);
        }
        movingId = null;
        draftOrder = null;
    }

    private void menu(View origin, int title, int[] labels, String[] glyphs, Runnable[] commands) {
        menu(origin, activity.getText(title), labels, glyphs, commands);
    }

    private void menu(View origin, CharSequence title, int[] labels, String[] glyphs, Runnable[] commands) {
        returnFocus = origin;
        modal = new FrameLayout(activity);
        modal.setBackgroundColor(0x16000000);
        addView(modal, new LayoutParams(MATCH, MATCH));
        boolean quick = origin == gear;
        int height = 455 - (4 - labels.length) * 72;
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(shape(0xFF151A24, 23, BORDER));
        panel.setPadding(px(15), px(15), px(15), px(15));
        LayoutParams position = new LayoutParams(px(421), px(height));
        position.gravity = quick ? Gravity.TOP | Gravity.RIGHT : Gravity.CENTER;
        if (quick) {
            position.topMargin = px(107);
            position.rightMargin = px(94);
        }
        modal.addView(panel, position);
        TextView heading = label(26, INK, true);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(px(12), 0, 0, 0);
        heading.setText(title);
        panel.addView(heading, new LinearLayout.LayoutParams(MATCH, px(62)));
        for (int i = 0; i < labels.length; i++) {
            FrameLayout row = new FrameLayout(activity);
            row.setFocusableInTouchMode(true);
            row.setContentDescription(activity.getString(labels[i]));
            row.setBackground(shape(0xFF1A202C, 14, 0xFF242D3B));
            row.setOnFocusChangeListener((v, has) -> v.setBackground(shape(has ? FOCUSED : 0xFF1A202C,
                    14, has ? INK : 0xFF242D3B)));
            Glyph art = new Glyph(glyphs[i]);
            row.addView(art, at(31, 34, 15, 14));
            TextView caption = label(22, INK, false);
            caption.setText(labels[i]);
            caption.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(caption, at(300, 63, 57, 0));
            row.addView(new Glyph("arrow"), at(22, 34, 352, 14));
            final Runnable action = commands[i];
            row.setOnClickListener(v -> {
                closeModal();
                action.run();
            });
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(MATCH, px(63));
            rowParams.bottomMargin = px(9);
            panel.addView(row, rowParams);
            actions.add(row);
        }
        TextView footer = label(17, MUTED, false);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(px(13), 0, 0, 0);
        footer.setText(R.string.cinema_back);
        panel.addView(footer, new LinearLayout.LayoutParams(MATCH, px(61)));
        actions.get(0).requestFocus();
    }

    private void closeModal() {
        if (modal == null) return;
        removeView(modal);
        modal = null;
        actions.clear();
        if (returnFocus != null && returnFocus.isAttachedToWindow()) returnFocus.requestFocus();
        returnFocus = null;
    }

    private final class AppCard extends FrameLayout {
        final boolean grid, app;
        final Item item;
        int gridRow, gridColumn;
        boolean requested;
        final ImageView art;
        final TextView title;
        final android.graphics.Rect visible = new android.graphics.Rect();

        AppCard(Item item, boolean grid, boolean app) {
            super(activity);
            this.item = item;
            this.grid = grid;
            this.app = app;
            setId(View.generateViewId());
            setFocusableInTouchMode(true);
            setContentDescription(Catalog.label(cfg, item));
            setClipToOutline(true);
            art = new ImageView(activity);
            art.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LayoutParams artSize = new LayoutParams(px(grid ? 175 : 167), px(grid ? 68 : 94), Gravity.CENTER);
            addView(art, artSize);
            title = label(grid ? 22 : 15, INK, false);
            title.setGravity(Gravity.CENTER);
            title.setMaxLines(1);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setPadding(px(9), 0, px(9), 0);
            title.setText(Catalog.label(cfg, item));
            addView(title, new LayoutParams(MATCH, MATCH));
            look(false);
            setOnFocusChangeListener((v, has) -> {
                look(has);
                if (!has || modal != null || rebuilding) return;
                if (grid && allApps) gridId = item.id;
                if (!grid && !allApps) {
                    contextId = item.id;
                    queueScene(item.id);
                }
            });
            setOnClickListener(v -> openItem.open(item, app));
        }

        private void look(boolean focused) {
            setBackground(shape(focused && grid ? FOCUSED : CARD, grid ? 17 : 10, BORDER));
            setForeground(focused ? new Stroke(grid ? 17 : 10, item.id.equals(movingId)) : null);
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            if (!requested && app && isShown() && getLocalVisibleRect(visible)) {
                requested = true;
                io.execute(() -> {
                    Bitmap picture = grid ? read(item.id, "logo.png", 560) : read(item.id, "banner.jpg", 440);
                    boolean banner = picture != null && !grid;
                    android.graphics.drawable.Drawable fallback = picture == null && item.info != null
                            ? Catalog.sharpIcon(activity, item.info) : null;
                    ui.post(() -> {
                        if (!active || !isAttachedToWindow()) {
                            if (picture != null) picture.recycle();
                            return;
                        }
                        if (picture != null) {
                            art.setScaleType(banner ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
                            art.setImageBitmap(picture);
                            title.setVisibility(GONE);
                        } else if (fallback != null) {
                            LayoutParams size = new LayoutParams(px(grid ? 46 : 33), px(grid ? 46 : 33),
                                    Gravity.TOP | Gravity.CENTER_HORIZONTAL);
                            size.topMargin = px(grid ? 29 : 13);
                            art.setLayoutParams(size);
                            art.setImageDrawable(fallback);
                            LayoutParams caption = new LayoutParams(MATCH, px(grid ? 47 : 34),
                                    Gravity.BOTTOM);
                            caption.bottomMargin = px(grid ? 13 : 5);
                            title.setLayoutParams(caption);
                        }
                    });
                });
            }
            super.dispatchDraw(canvas);
        }
    }

    private final class Stroke extends android.graphics.drawable.Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int radius;

        Stroke(int radius, boolean moving) {
            this.radius = radius;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(px(3));
            paint.setColor(INK);
            if (moving) paint.setPathEffect(new android.graphics.DashPathEffect(new float[] {px(10), px(6)}, 0));
        }

        @Override public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float pad = paint.getStrokeWidth() / 2f;
            canvas.drawRoundRect(b.left + pad, b.top + pad, b.right - pad, b.bottom - pad,
                    px(radius), px(radius), paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private final class Glyph extends View {
        private final String name;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        Glyph(String name) {
            super(activity);
            this.name = name;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.55f);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(INK);
        }

        @Override
        protected void onDraw(Canvas c) {
            c.save();
            c.translate(getWidth() / 2f, getHeight() / 2f);
            c.scale(unit, unit);
            switch (name) {
                case "gear":
                    path.reset();
                    for (int i = 0; i < 48; i++) {
                        double angle = (i / 6) * Math.PI / 4 + (i % 6 - 2.5) * .12;
                        float radius = i % 6 == 2 || i % 6 == 3 ? 11 : 8.5f;
                        float x = (float) Math.cos(angle) * radius, y = (float) Math.sin(angle) * radius;
                        if (i == 0) path.moveTo(x, y);
                        else path.lineTo(x, y);
                    }
                    path.close();
                    c.drawPath(path, paint);
                    c.drawCircle(0, 0, 3.3f, paint);
                    break;
                case "favorite":
                    points(c, -8, 10, -8, -10, 8, -10, 8, 10, 0, 5, -8, 10);
                    break;
                case "sliders":
                    for (int i = -1; i <= 1; i++) {
                        c.drawLine(-10, i * 7, 10, i * 7, paint);
                        c.drawCircle(i % 2 == 0 ? 4 : -4, i * 7, 2.3f, paint);
                    }
                    break;
                case "tv":
                    c.drawRoundRect(-11, -8, 11, 7, 3, 3, paint);
                    c.drawLine(-5, 11, 5, 11, paint);
                    break;
                case "home":
                    points(c, -11, -1, 0, -11, 11, -1);
                    points(c, -8, -3, -8, 10, -3, 10, -3, 4, 3, 4, 3, 10, 8, 10, 8, -3);
                    break;
                default:
                    points(c, -2, -6, 4, 0, -2, 6);
            }
            c.restore();
        }

        private void points(Canvas canvas, float... xy) {
            path.reset();
            path.moveTo(xy[0], xy[1]);
            for (int i = 2; i < xy.length; i += 2) path.lineTo(xy[i], xy[i + 1]);
            canvas.drawPath(path, paint);
        }
    }

    private TextView label(int size, int color, boolean bold) {
        TextView label = new TextView(activity);
        label.setTextColor(color);
        label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(size));
        label.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        label.setIncludeFontPadding(false);
        return label;
    }

    private GradientDrawable shape(int fill, int radius, int border) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(px(radius));
        if (border != Color.TRANSPARENT) shape.setStroke(px(1), border);
        return shape;
    }

    private int px(int n) {
        return Math.max(n == 0 ? 0 : 1, Math.round(n * unit));
    }

    private LayoutParams at(int width, int height, int x, int y) {
        LayoutParams params = new LayoutParams(px(width), px(height));
        params.leftMargin = px(x);
        params.topMargin = px(y);
        return params;
    }
}
