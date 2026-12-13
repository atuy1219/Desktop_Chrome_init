package com.atuy.chromemobilecompat;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.lang.reflect.*;
import java.util.*;
import java.lang.ref.WeakReference;
import com.atuy.chromemobilecompat.compat.XC_MethodHook;
import java.util.function.BooleanSupplier;
import com.atuy.chromemobilecompat.compat.XposedBridge;

/** Local Chrome NTP bridge fallback, not the missing native Omnibox provider. */
final class MostVisitedFallback {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int MAX_SITES = 6;
    private static final long SNAPSHOT_AGE_MS = 15 * 60 * 1000L;
    private static final String GURL = "org.chromium.url.GURL";
    private static final int MAX_PENDING = 128;
    private static volatile boolean callbackHooked;
    // Use object identity, never equals(): a promoted tile can share a URL
    // with a personal tile. The queue holds only weak references.
    private static final ArrayDeque<WeakReference<Object>> personal = new ArrayDeque<>();
    private static WeakReference<Object> capturedProfile = new WeakReference<>(null);
    private static List<Site> captured = Collections.emptyList();
    private static long capturedAt;

    static boolean captureReady() { return callbackHooked; }

    record Binding(Method factory, Method callback, Field observer, Field delegate, Field link, Field profile) {}

    static Binding bind(PatchRuntime runtime, Map<String, String> targets) throws Exception {
        var factory = runtime.method(targets, "factory", true);
        var callback = runtime.method(targets, "callback", false);
        var observer = runtime.field(targets, "observer", false);
        var delegate = runtime.field(targets, "delegate", false);
        var link = runtime.field(targets, "link", false);
        var profile = runtime.field(targets, "profile", false);
        if (observer.getDeclaringClass() != callback.getDeclaringClass()
                || delegate.getDeclaringClass() != observer.getType()
                || link.getDeclaringClass() != delegate.getType()
                || profile.getDeclaringClass() != delegate.getType()
                || link.getType() != callback.getDeclaringClass()
                || !ExtraUiFingerprints.PROFILE.equals(profile.getType().getName()))
            throw new NoSuchFieldException("NTP profile backreference");
        for (Field field : List.of(observer, delegate, link, profile)) field.setAccessible(true);
        validate(factory, callback);
        return new Binding(factory, callback, observer, delegate, link, profile);
    }

    private static void validate(Method factory, Method callback) throws NoSuchMethodException {
        var args = factory.getParameterTypes();
        var result = factory.getReturnType();
        if (factory.getDeclaringClass() != callback.getDeclaringClass()
                || !Modifier.isStatic(factory.getModifiers()) || args.length != 5
                || args[0] != String.class || !GURL.equals(args[1].getName())
                || args[2] != int.class || args[3] != int.class || args[4] != int.class
                || result.isPrimitive()
                || Modifier.isStatic(callback.getModifiers()) || callback.getReturnType() != void.class
                || !Arrays.equals(callback.getParameterTypes(), new Class<?>[]{boolean.class, List.class}))
            throw new NoSuchMethodException("NTP callbacks");
        result.getDeclaredConstructor(args);
    }

    static synchronized void installCapture(Binding binding) throws Throwable {
        if (callbackHooked) return;
        var factoryHook = XposedBridge.hookMethod(binding.factory(), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                // Chromium SiteSuggestion(title, url, titleSource, source, section).
                // Only TileSource.TOP_SITES (0), captured at the JNI factory.
                Object result = param.getResult();
                if (result != null && Integer.valueOf(0).equals(param.args[3])) {
                    synchronized (personal) {
                        if (personal.size() >= MAX_PENDING) personal.removeFirst();
                        personal.addLast(new WeakReference<>(result));
                    }
                }
            }
        });
        try {
            XposedBridge.hookMethod(binding.callback(), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args[1] instanceof List<?> list) capture(binding, param.thisObject, list);
                }
            });
            callbackHooked = true;
            XposedBridge.log("Most visited: native NTP callback installed");
        } catch (Throwable error) {
            factoryHook.unhook();
            throw error;
        }
    }

    private static boolean personalSite(Object item) {
        synchronized (personal) {
            for (var it = personal.iterator(); it.hasNext();) {
                var current = it.next().get();
                if (current == null) it.remove();
                else if (current == item) return true;
            }
            return false;
        }
    }

    private static void capture(Binding binding, Object bridge, List<?> list) {
        try {
            Object observer = binding.observer().get(bridge);
            if (observer == null) return;
            Object delegate = binding.delegate().get(observer);
            if (delegate == null || binding.link().get(delegate) != bridge) return;
            Object profile = binding.profile().get(delegate);
            if(profile==null || !Boolean.FALSE.equals(profile.getClass()
                    .getMethod("isOffTheRecord").invoke(profile)))return;
            List<Site> sites=new ArrayList<>();
            Set<String> seen=new HashSet<>();
            for(Object item:list){
                Site site=site(item);
                if(site!=null && seen.add(site.url))sites.add(site);
                if(sites.size()>=MAX_SITES)break;
            }
            synchronized(MostVisitedFallback.class){
                capturedProfile=new java.lang.ref.WeakReference<>(profile);
                captured=sites;
                capturedAt=android.os.SystemClock.elapsedRealtime();
            }
            XposedBridge.log("Most visited: captured local NTP personal tiles="+sites.size());
            MAIN.post(CurrentPageCardFix::refreshAfterFaviconResolved);
        }catch(Throwable failure){XposedBridge.log("Most visited capture unavailable",failure);}
    }

    private static synchronized List<Site> snapshot(Object profile){
        if (capturedProfile.get() == null || android.os.SystemClock.elapsedRealtime()-capturedAt > SNAPSHOT_AGE_MS) {
            captured = Collections.emptyList();
            capturedProfile.clear();
        }
        if (capturedProfile.get() != profile) return Collections.emptyList();
        return new ArrayList<>(captured);
    }
    private static final class Site {
        final String title, url;
        final Object gurl;
        Site(String title, String url, Object gurl) {
            this.title = title; this.url = url; this.gurl = gurl;
        }
    }
    static boolean nativePresent(ViewGroup dropdown) {
        try {
            Object adapter = dropdown.getClass().getMethod("getAdapter").invoke(dropdown);
            if (adapter == null) return false;
            Method count = adapter.getClass().getMethod("getItemCount");
            Method type = adapter.getClass().getMethod("getItemViewType",int.class);
            for (int i=0,n=(Integer)count.invoke(adapter);i<Math.min(n,40);i++)
                if ((Integer)type.invoke(adapter,i)==7) return true; // TILE_NAVSUGGEST
        } catch (Throwable ignored) {}
        return false;
    }
    static void request(Activity activity, ViewGroup dropdown, Object tab, TextView bar,
            LinearLayout destination, BooleanSupplier active, Runnable onChanged) {
        if (!captureReady() || tab == null || !active.getAsBoolean() || nativePresent(dropdown)) return;
        try {
            Method getter = tab.getClass().getMethod("getProfile");
            if (!ExtraUiFingerprints.PROFILE.equals(getter.getReturnType().getName())) return;
            Object profile = getter.invoke(tab);
            if (profile == null || !Boolean.FALSE.equals(profile.getClass()
                    .getMethod("isOffTheRecord").invoke(profile))) return;
            List<Site> saved = snapshot(profile);
            if (saved.isEmpty()) return;
            render(activity, dropdown, tab, bar, destination, saved, active);
            onChanged.run();
            XposedBridge.log("Most visited fallback: reused local NTP tiles=" + saved.size());
        } catch (Throwable error) {
            XposedBridge.log("Most visited fallback unavailable", error);
        }
    }

    private static Site site(Object item) {
        if (item == null || !personalSite(item)) return null;
        try {
            Field title = null, url = null;
            for (Field f : item.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (f.getType() == String.class) {
                    if (title != null) return null;
                    title = f;
                } else if (GURL.equals(f.getType().getName())) {
                    if (url != null) return null;
                    url = f;
                }
            }
            if (title == null || url == null) return null;
            title.setAccessible(true);
            url.setAccessible(true);
            Object gurl = url.get(item);
            String spec = CurrentPageCardFix.getGurlSpec(gurl);
            if (!CurrentPageCardFix.validUrl(spec)) return null;
            String label = (String) title.get(item);
            return new Site(TextUtils.isEmpty(label) ? Uri.parse(spec).getHost() : label, spec, gurl);
        } catch (Throwable ignored) { return null; }
    }

    private record Tile(View root, ImageView icon) {}

    private static int res(Context c, String name, String type) {
        return c.getResources().getIdentifier(name, type, "com.android.chrome");
    }

    private static int dim(Context c, String name, int fallback) {
        return NativeOmniboxPageCard.dimension(c, name, fallback);
    }

    private static Drawable iconBackground(Activity activity) {
        int nativeBg = res(activity, "tile_view_icon_background_modern_updated", "drawable");
        if (nativeBg != 0) {
            try { return activity.getDrawable(nativeBg); }
            catch (android.content.res.Resources.NotFoundException ignored) {}
        }
        int colorId = res(activity, "search_suggestion_bg_color", "color");
        boolean night = (activity.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(colorId != 0 ? activity.getColor(colorId) : night ? 0xff11151b : 0xfff1f3f4);
        return circle;
    }

    private static Tile createTile(Activity activity, LinearLayout strip, String title,
            int primary, int width, int height) {
        int layout = res(activity, "suggestions_tile_view", "layout");
        if (layout != 0) {
            try {
                View root = LayoutInflater.from(activity).inflate(layout, strip, false);
                View background = root.findViewById(res(activity, "tile_view_icon_background", "id"));
                if (background != null
                        && root.findViewById(res(activity, "tile_view_icon", "id")) instanceof ImageView icon
                        && root.findViewById(res(activity, "tile_view_title", "id")) instanceof TextView label) {
                    background.setBackground(iconBackground(activity));
                    root.setMinimumHeight(height);
                    label.setLines(1);
                    label.setText(title);
                    return new Tile(root, icon);
                }
            } catch (RuntimeException ignored) {
                // Release Chrome can strip the XML name or inline its inflater.
            }
        }

        // Chromium 160: suggestions_tile_view -> tile_no_text_view + tile_text_view.
        // Independent frames keep every icon aligned even with long titles.
        FrameLayout root = new FrameLayout(activity);
        root.setMinimumHeight(height);
        int edge = dim(activity, "tile_view_icon_size", 48);
        int glyph = dim(activity, "tile_view_icon_size_modern", 24);
        View background = new View(activity);
        background.setBackground(iconBackground(activity));
        FrameLayout.LayoutParams bg = new FrameLayout.LayoutParams(edge, edge, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        bg.topMargin = dim(activity, "tile_view_icon_background_margin_top_modern", 8);
        root.addView(background, bg);

        ImageView icon = new ImageView(activity);
        FrameLayout.LayoutParams image = new FrameLayout.LayoutParams(glyph, glyph, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        image.topMargin = dim(activity, "tile_view_icon_margin_top_modern", 19);
        root.addView(icon, image);

        TextView label = new TextView(activity);
        label.setText(title);
        label.setTextSize(12);
        label.setTextColor(primary);
        label.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        FrameLayout.LayoutParams text = new FrameLayout.LayoutParams(width, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        text.topMargin = dim(activity, "tile_view_title_margin_top_modern", 64);
        int inset = dim(activity, "tile_view_padding", 4);
        label.setPaddingRelative(inset, 0, inset, 0);
        root.addView(label, text);
        return new Tile(root, icon);
    }

    private static void render(Activity a, ViewGroup dropdown, Object tab, TextView bar,
            LinearLayout target, List<Site> sites, BooleanSupplier active) {
        target.removeAllViews();
        // Native MostVisitedTilesProcessor sets APPLY_BACKGROUND=false.
        HorizontalScrollView scroll = new HorizontalScrollView(a);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFillViewport(false);
        LinearLayout strip = new LinearLayout(a);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        int header = dim(a, "omnibox_suggestion_header_padding_start", 24);
        int tilePadding = dim(a, "tile_view_padding", 4);
        int gutter = dim(a, "omnibox_carousel_suggestion_minimum_item_spacing", 12);
        int width = dim(a, "tile_view_width", 80);
        int height = dim(a, "tile_view_min_height", 86);
        strip.setPaddingRelative(Math.max(0, header - tilePadding),
                dim(a, "omnibox_carousel_suggestion_padding_smaller", 5),
                Math.max(0, header - tilePadding), dim(a, "omnibox_carousel_suggestion_padding", 12));
        scroll.addView(strip, new FrameLayout.LayoutParams(-2, -2));

        int color = bar.getCurrentHintTextColor();
        for (Site site : sites) {
            Tile tile = createTile(a, strip, site.title, color, width, height);
            ImageView icon = tile.icon();
            OmniboxIcons.pageDecoration(icon, null, color);
            tile.root().setContentDescription(site.title);
            tile.root().setFocusable(true);
            tile.root().setOnClickListener(v -> {
                if (!active.getAsBoolean() || nativePresent(dropdown)) return;
                if (bar instanceof android.widget.EditText edit) {
                    edit.setText(site.url);
                    edit.setSelection(edit.length());
                    edit.onEditorAction(EditorInfo.IME_ACTION_GO);
                }
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, -2);
            if (strip.getChildCount() > 0) params.setMarginStart(gutter);
            strip.addView(tile.root(), params);
            ChromeUiDiscovery.requestSiteFavicon(tab, a.getClassLoader(), site.gurl,
                    dim(a, "tile_view_icon_size_modern", 24), bitmap -> {
                        if (active.getAsBoolean() && icon.isAttachedToWindow()) OmniboxIcons.favicon(icon, bitmap);
                    });
        }
        target.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
        target.setVisibility(View.VISIBLE);
    }
    private MostVisitedFallback(){}
}
