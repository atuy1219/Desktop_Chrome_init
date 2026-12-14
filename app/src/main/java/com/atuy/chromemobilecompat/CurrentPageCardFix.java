package com.atuy.chromemobilecompat;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Supplier;

import com.atuy.chromemobilecompat.compat.XC_MethodHook;
import com.atuy.chromemobilecompat.compat.XposedBridge;

/**
 * Android-only companion to the native Chromium edit-URL suggestion.
 *
 * The Desktop Android C++ build disables ZeroSuggestVerbatimMatchProvider on
 * ordinary web pages, so the existing Java EditUrlSuggestionProcessor has no
 * what-you-typed match to render. This view adds only the missing current-page
 * row without changing Chromium's suggestion list, URL edit text, or IME
 * behavior. Uses Android view IDs and validated live Tab data, not R8 names.
 *
 * A failed Tab/URL lookup is a no-op: never use a shortened display URL for
 * Share, Copy or Edit.
 */
final class CurrentPageCardFix {
    private static final String TAG = "ChromeMobileCompat";
    private static final String TARGET_PACKAGE = "com.android.chrome";
    private static final Map<TextView, CardSession> SESSIONS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static boolean installed;

    private static final class Page {
        final String url;
        final String title;
        final Bitmap favicon;
        final Boolean offTheRecord;
        final Object tab;

        Page(String url, String title, Bitmap favicon, Boolean offTheRecord, Object tab) {
            this.url = url;
            this.title = title;
            this.favicon = favicon;
            this.offTheRecord = offTheRecord;
            this.tab = tab;
        }
    }

    private static final class CardSession {
        final TextView urlBar;
        final String displayBeforeFocus;
        ViewGroup dropdown;
        FrameLayout suggestionContainer;
        ViewGroup card;
        ViewGroup clipboardCard;
        LinearLayout mostVisited;
        ImageView pageIcon;
        int baselineTopPadding;
        int cardHeight;
        int reservedHeight;
        android.view.ViewTreeObserver.OnPreDrawListener layoutObserver;

        CardSession(TextView urlBar, String displayBeforeFocus) {
            this.urlBar = urlBar;
            this.displayBeforeFocus = displayBeforeFocus;
        }
    }

    static synchronized void install() {
        if (installed) return;
        try {
            Method focus = TextView.class.getDeclaredMethod(
                    "onFocusChanged", boolean.class, int.class, Rect.class);
            focus.setAccessible(true);
            XposedBridge.hookMethod(focus, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof TextView)
                            || !(param.args[0] instanceof Boolean)) return;
                    TextView view = (TextView) param.thisObject;
                    if (!isChromeUrlBar(view)) return;
                    if ((Boolean) param.args[0]) {
                        onFocus(view);
                    } else {
                        CardSession session = SESSIONS.remove(view);
                        if (session != null) removeCard(session);
                    }
                }
            });
            installed = true;
            XposedBridge.log("Current-page card: Android focus observer installed");
        } catch (Throwable e) {
            XposedBridge.log("Current-page card observer unavailable", e);
        }
    }

    /**
     * The first UI focus can race the package-version DEX survey. If the
     * favicon accessor becomes available later, replace only a still-active,
     * empty-input card. Never interrupt text entry or edit suggestions.
     */
    static void refreshAfterFaviconResolved() {
        List<CardSession> active;
        synchronized (SESSIONS) {
            active = new ArrayList<>(SESSIONS.values());
        }
        for (CardSession session : active) {
            if (session.card == null || !session.urlBar.hasFocus()
                    || !TextUtils.isEmpty(session.urlBar.getText())) {
                continue;
            }
            removeCard(session);
            session.urlBar.postDelayed(() -> tryShow(session, 0), 45);
        }
    }

    private static boolean isChromeUrlBar(TextView view) {
        try {
            return TARGET_PACKAGE.equals(view.getContext().getPackageName())
                    && view.getId() != View.NO_ID
                    && "url_bar".equals(
                            view.getResources().getResourceEntryName(view.getId()));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void onFocus(TextView urlBar) {
        CardSession old = SESSIONS.get(urlBar);
        if (old != null) removeCard(old);

        CardSession session = new CardSession(
                urlBar, String.valueOf(urlBar.getText()));
        SESSIONS.put(urlBar, session);

        // A TextWatcher is Android's public API; do not intercept Chromium's
        // obfuscated autocomplete methods or replace any existing listener.
        if (!WATCHERS.containsKey(urlBar)) {
            try {
                urlBar.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(
                            CharSequence s, int start, int count, int after) {}
                    @Override public void onTextChanged(
                            CharSequence s, int start, int before, int count) {
                        CardSession active = SESSIONS.get(urlBar);
                        if (active == null) return;
                        if (!TextUtils.isEmpty(s)) {
                            removeCard(active);
                        } else if (urlBar.hasFocus()) {
                            urlBar.postDelayed(() -> tryShow(active, 0), 30);
                        }
                    }
                    @Override public void afterTextChanged(Editable s) {}
                });
                // Avoid setTag(key), which demands an app-resource ID key.
                WATCHERS.put(urlBar, Boolean.TRUE);
            } catch (Throwable e) {
                XposedBridge.log("Current-page card TextWatcher unavailable", e);
            }
        }
        urlBar.postDelayed(() -> tryShow(session, 0), 100);
    }

    private static final Map<TextView, Boolean> WATCHERS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static boolean nativePageCardPresent(ViewGroup dropdown) {
        try {
            Object adapter = dropdown.getClass().getMethod("getAdapter").invoke(dropdown);
            if (adapter != null) {
                Method count = adapter.getClass().getMethod("getItemCount");
                Method type = adapter.getClass().getMethod("getItemViewType", int.class);
                int size = (Integer) count.invoke(adapter);
                for (int i = 0; i < Math.min(size, 40); i++) {
                    if (((Integer) type.invoke(adapter, i)) == 1) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void tryShow(CardSession session, int attempt) {
        TextView bar = session.urlBar;
        if (!bar.hasFocus() || SESSIONS.get(bar) != session
                || !TextUtils.isEmpty(bar.getText())) return;
        if (session.card != null) return;

        Activity activity = activityFor(bar.getContext());
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        int dropdownId = bar.getResources().getIdentifier(
                "omnibox_suggestions_dropdown", "id", TARGET_PACKAGE);
        View dropdown = dropdownId == 0 ? null : activity.findViewById(dropdownId);
        if (!(dropdown instanceof ViewGroup)
                || !(dropdown.getParent() instanceof FrameLayout)
                || !dropdown.isShown()
                || dropdown.getWidth() <= 0) {
            if (attempt < 12) {
                bar.postDelayed(() -> tryShow(session, attempt + 1), 90);
            }
            return;
        }

        boolean nativePage = nativePageCardPresent((ViewGroup) dropdown);
        Page page = findPage(activity, session.displayBeforeFocus);
        final Object activeTab = page != null ? page.tab : findActiveTab(activity);
        final Boolean offTheRecord = page != null ? page.offTheRecord : verifiedOffTheRecord(activeTab);
        if (page == null && !Boolean.FALSE.equals(offTheRecord)) return;

        try {
            session.dropdown = (ViewGroup) dropdown;
            session.suggestionContainer = (FrameLayout) dropdown.getParent();
            session.baselineTopPadding = dropdown.getPaddingTop();
            final int sideSpacing = NativeOmniboxPageCard.dimension(
                    activity, "omnibox_suggestion_side_spacing_smallest", 8);
            final int nativeRowWidth = Math.max(
                    dp(activity, 140), dropdown.getWidth() - 2 * sideSpacing);
            LinearLayout cardGroup = new LinearLayout(activity);
            cardGroup.setOrientation(LinearLayout.VERTICAL);
            cardGroup.setClipChildren(false);
            if (page != null && !nativePage) {
            NativeOmniboxPageCard.RenderedCard rendered = NativeOmniboxPageCard.build(
                    activity, (ViewGroup) dropdown,
                    page.title, page.url, page.favicon, session.urlBar,
                    Boolean.TRUE.equals(page.offTheRecord), nativeRowWidth);
            if (rendered != null) {
                session.card = rendered.row;
                session.pageIcon = rendered.pageIcon;
            } else {
                // If no native suggestion view can be constructed, use the fallback.
                // Keep the feature usable, but copy the actual suggestion
                // colors/background rather than applying unrelated Android
                // Activity-theme colors (which were illegible in dark mode).
                session.card = buildCard(activity, session, page);
                NativeOmniboxPageCard.styleLegacyFallback(
                        (ViewGroup) dropdown, session.card);
                XposedBridge.log("Current-page card: native row unavailable; "
                        + "styled fallback based on Chrome's own suggestion row");
            }
                if (session.card != null) cardGroup.addView(session.card,
                        new LinearLayout.LayoutParams(-1,-2));
            }
            ViewGroup clipboardCard = NativeClipboardSuggestion.maybeBuild(
                    activity, (ViewGroup) dropdown, session.urlBar, offTheRecord,
                    () -> findActiveTab(activity) == activeTab
                            && Boolean.FALSE.equals(verifiedOffTheRecord(activeTab)));
            session.clipboardCard = clipboardCard;
            if (clipboardCard != null) {
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1,-2);
                cp.topMargin = cardGroup.getChildCount() == 0 ? 0 : dp(activity,12);
                cardGroup.addView(clipboardCard,cp);
            }
            if (Boolean.FALSE.equals(offTheRecord) && MostVisitedFallback.captureReady()
                    && !MostVisitedFallback.nativePresent(session.dropdown)) {
                session.mostVisited = new LinearLayout(activity);
                session.mostVisited.setOrientation(LinearLayout.VERTICAL);
                session.mostVisited.setVisibility(View.GONE);
                LinearLayout.LayoutParams mp=new LinearLayout.LayoutParams(-1,-2);
                // The Chrome 160 carousel supplies its own top/bottom padding.
                cardGroup.addView(session.mostVisited,mp);
            }
            session.card = cardGroup;
            if(cardGroup.getChildCount()==0){removeCard(session);return;}
            session.card.measure(
                    View.MeasureSpec.makeMeasureSpec(nativeRowWidth,
                            View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            session.cardHeight = session.card.getMeasuredHeight();
            if (session.cardHeight <= 0 && session.mostVisited == null) {
                removeCard(session);
                return;
            }
            final int afterCardSpacing = dp(activity, 12);
            session.reservedHeight = session.cardHeight == 0 ? 0 : session.cardHeight + afterCardSpacing;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    nativeRowWidth, session.cardHeight, Gravity.TOP | Gravity.START);
            lp.leftMargin = sideSpacing;
            lp.rightMargin = sideSpacing;
            lp.topMargin = dropdown.getTop() + session.baselineTopPadding;
            session.suggestionContainer.addView(session.card, lp);
            dropdown.setPaddingRelative(
                    dropdown.getPaddingStart(),
                    session.baselineTopPadding + session.reservedHeight,
                    dropdown.getPaddingEnd(), dropdown.getPaddingBottom());
            session.card.setElevation(dp(activity, 1));
            session.card.bringToFront();
            // Start async favicon work after the actual row is attached.
            XposedBridge.log("Current-page favicon: initialBitmap="
                    + (page != null && OmniboxIcons.valid(page.favicon)) + " target=" + (session.pageIcon != null));
            if (page != null && session.pageIcon != null && !OmniboxIcons.valid(page.favicon)) {
                requestPageFavicon(session, activity, page, session.pageIcon);
            }

            // Chrome can update OmniboxAlignment.paddingTop after the first
            // suggestion list has been shown (IME and bottom/top toolbar
            // transitions). Reapply the row inset when Chromium replaces
            // RecyclerView's padding, and follow its measured dropdown top.
            // No native suggestion adapter or scroll position is modified.
            session.layoutObserver = () -> {
                if (session.card == null || session.dropdown == null
                        || !session.urlBar.hasFocus()) return true;
                if (session.pageIcon != null && nativePageCardPresent(session.dropdown)) {
                    removeCard(session);
                    session.urlBar.post(() -> tryShow(session,0));
                    return true;
                }
                if (session.mostVisited != null && session.mostVisited.getVisibility()==View.VISIBLE
                        && MostVisitedFallback.nativePresent(session.dropdown)) {
                    session.mostVisited.removeAllViews();
                    session.mostVisited.setVisibility(View.GONE);
                    resizeCard(session,activity,nativeRowWidth);
                }
                if (session.clipboardCard != null
                        && NativeClipboardSuggestion.nativeClipboardPresent(session.dropdown)) {
                    // A real native candidate arrived after our fallback.
                    // Rebuild once without the duplicate; preserve normal card flow.
                    removeCard(session);
                    session.urlBar.post(() -> tryShow(session, 0));
                    return true;
                }
                int actualPadding = session.dropdown.getPaddingTop();
                int expectedPadding = session.baselineTopPadding + session.reservedHeight;
                if (actualPadding != expectedPadding
                        && actualPadding < session.reservedHeight) {
                    session.baselineTopPadding = actualPadding;
                    session.dropdown.setPaddingRelative(
                            session.dropdown.getPaddingStart(),
                            actualPadding + session.reservedHeight,
                            session.dropdown.getPaddingEnd(),
                            session.dropdown.getPaddingBottom());
                }
                ViewGroup.LayoutParams base = session.card.getLayoutParams();
                if (base instanceof FrameLayout.LayoutParams) {
                    FrameLayout.LayoutParams layout =
                            (FrameLayout.LayoutParams) base;
                    int wantedTop = session.dropdown.getTop()
                            + session.baselineTopPadding;
                    if (layout.topMargin != wantedTop) {
                        layout.topMargin = wantedTop;
                        session.card.setLayoutParams(layout);
                    }
                }
                return true;
            };
            session.dropdown.getViewTreeObserver()
                    .addOnPreDrawListener(session.layoutObserver);
            session.suggestionContainer.requestLayout();
            if (session.mostVisited != null) {
                final LinearLayout target = session.mostVisited;
                MostVisitedFallback.request(activity,session.dropdown,activeTab,bar,target,
                        () -> SESSIONS.get(bar)==session && bar.hasFocus()
                                && TextUtils.isEmpty(bar.getText())
                                && session.mostVisited==target
                                && findActiveTab(activity)==activeTab
                                && Boolean.FALSE.equals(verifiedOffTheRecord(activeTab)),
                        () -> resizeCard(session,activity,nativeRowWidth));
            }
            XposedBridge.log("Current-page card: shown, heightPx=" + session.cardHeight
                    + " (URL from active Chrome tab)");
        } catch (Throwable e) {
            XposedBridge.log("Current-page card insertion failed", e);
            removeCard(session);
        }
    }

    private static void resizeCard(CardSession session,Activity activity,int width) {
        if(session.card==null || session.dropdown==null || !session.urlBar.hasFocus())return;
        session.card.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
        int height=session.card.getMeasuredHeight();
        int actual=session.dropdown.getPaddingTop();
        if(actual != session.baselineTopPadding+session.reservedHeight && actual<session.reservedHeight)
            session.baselineTopPadding=actual;
        session.cardHeight=height;
        session.reservedHeight=height==0?0:height+dp(activity,12);
        ViewGroup.LayoutParams lp=session.card.getLayoutParams();
        if(lp!=null){lp.height=height;session.card.setLayoutParams(lp);}
        session.dropdown.setPaddingRelative(session.dropdown.getPaddingStart(),
                session.baselineTopPadding+session.reservedHeight,
                session.dropdown.getPaddingEnd(),session.dropdown.getPaddingBottom());
    }

    private static LinearLayout buildCard(Activity activity, CardSession session, Page page) {
        int primary = themeColor(activity, android.R.attr.textColorPrimary, 0xff202124);
        int secondary = themeColor(activity, android.R.attr.textColorSecondary, 0xff5f6368);
        int background = themeColor(activity, android.R.attr.colorBackground, 0xffffffff);

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(activity, 16), dp(activity, 12),
                dp(activity, 16), dp(activity, 8));
        card.setBackgroundColor(background);
        card.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);

        LinearLayout heading = new LinearLayout(activity);
        heading.setOrientation(LinearLayout.HORIZONTAL);
        heading.setGravity(Gravity.CENTER_VERTICAL);

        ImageView favicon = new ImageView(activity);
        int edge = OmniboxIcons.pageIconSize(activity);
        heading.addView(favicon, new LinearLayout.LayoutParams(edge, edge));
        OmniboxIcons.pageDecoration(favicon, page.favicon, secondary);
        session.pageIcon = favicon;

        LinearLayout texts = new LinearLayout(activity);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textLp.leftMargin = dp(activity, 12);
        TextView title = new TextView(activity);
        title.setText(page.title);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        title.setTextColor(primary);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(title);
        TextView url = new TextView(activity);
        url.setText(page.url);
        url.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        url.setTextColor(secondary);
        url.setSingleLine(true);
        url.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(url);
        heading.addView(texts, textLp);
        heading.setOnClickListener(v -> {
            // The native page card opens the current suggestion. The page is
            // already active; simply clear the focused editor.
            session.urlBar.clearFocus();
        });
        card.addView(heading, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 48)));

        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);

        addAction(activity, actions, "share", "共有", "Share",
                "ic_share_white_24dp",
                secondary, v -> {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_TEXT, page.url);
                    activity.startActivity(Intent.createChooser(send, null));
                });
        addAction(activity, actions, "copy", "コピー", "Copy",
                "ic_content_copy",
                secondary, v -> {
                    ClipboardManager clipboard = (ClipboardManager)
                            activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("URL", page.url));
                    }
                });
        addAction(activity, actions, "edit", "編集", "Edit",
                "ic_edit_24dp",
                secondary, v -> {
                    if (session.urlBar instanceof EditText) {
                        EditText edit = (EditText) session.urlBar;
                        edit.setText(page.url);
                        edit.setSelection(edit.length());
                    }
                });
        card.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 48)));
        return card;
    }

    private static void addAction(Activity activity, LinearLayout parent,
            String key, String japanese, String english,
            String chromeDrawable, int tint,
            View.OnClickListener click) {
        final boolean ja = activity.getResources()
                .getConfiguration().getLocales().get(0)
                .getLanguage().equals("ja");
        LinearLayout button = new LinearLayout(activity);
        button.setGravity(Gravity.CENTER);
        button.setOrientation(LinearLayout.HORIZONTAL);
        button.setContentDescription(ja ? japanese : english);
        button.setClickable(true);
        button.setFocusable(true);
        TypedValue out = new TypedValue();
        if (activity.getTheme().resolveAttribute(
                android.R.attr.selectableItemBackground, out, true)
                && out.resourceId != 0) {
            button.setBackgroundResource(out.resourceId);
        }
        ImageView icon = new ImageView(activity);
        OmniboxIcons.action(icon, chromeDrawable, tint);
        int iconSize = OmniboxIcons.actionIconSize(activity);
        button.addView(icon, new LinearLayout.LayoutParams(iconSize, iconSize));
        TextView label = new TextView(activity);
        label.setText(ja ? japanese : english);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setTextColor(tint);
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        l.leftMargin = dp(activity, 5);
        button.addView(label, l);
        button.setOnClickListener(click);
        parent.addView(button, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
    }

    private static void requestPageFavicon(CardSession session, Activity activity,
            Page page, ImageView image) {
        // The callback can arrive after focus loss or navigation. Never put
        // an old tab's favicon on a different page or recreate the card.
        java.util.function.Consumer<Bitmap> accept = bitmap -> session.urlBar.post(() -> {
            if (!OmniboxIcons.valid(bitmap) || SESSIONS.get(session.urlBar) != session
                    || session.card == null || !session.urlBar.hasFocus()
                    || !TextUtils.isEmpty(session.urlBar.getText())
                    || !image.isAttachedToWindow() || session.pageIcon != image
                    || findActiveTab(activity) != page.tab
                    || !page.url.equals(getTabUrl(page.tab, session.displayBeforeFocus))) return;
            OmniboxIcons.favicon(image, bitmap);
            XposedBridge.log("Current-page favicon: Chrome bitmap applied");
        });
        Object gurl = currentGurl(page.tab, page.url);
        ChromeUiDiscovery.requestFavicon(page.tab, activity.getClassLoader(),
                gurl, OmniboxIcons.pageIconSize(activity), accept);
        // A favicon can become available after the tab finishes loading even
        // if the Promise entry point was inlined. Use bounded retries only.
        for (long delay : new long[]{250L, 1000L, 2500L}) {
            session.urlBar.postDelayed(() -> {
                if (SESSIONS.get(session.urlBar) != session || session.card == null
                        || !session.urlBar.hasFocus() || !image.isAttachedToWindow()
                        || session.pageIcon != image) return;
                Bitmap bitmap = ChromeUiDiscovery.currentFavicon(
                        page.tab, activity.getClassLoader());
                if (OmniboxIcons.valid(bitmap)) accept.accept(bitmap);
            }, delay);
        }
    }

    private static Object currentGurl(Object tab, String verifiedUrl) {
        for (Method method : tab.getClass().getMethods()) {
            if (method.getParameterCount() != 0
                    || !method.getReturnType().getName().equals("org.chromium.url.GURL")) continue;
            try {
                Object value = method.invoke(tab);
                if (verifiedUrl.equals(getGurlSpec(value))) return value;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Page findPage(Activity activity, String displayUrl) {
        Object tab = findActiveTab(activity);
        if (tab == null) return null;
        String url = getTabUrl(tab, displayUrl);
        if (url == null) return null;
        Uri parsed = Uri.parse(url);
        String scheme = parsed.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return null;
        }
        String title = callString(tab, "getTitle");
        if (TextUtils.isEmpty(title)) title = parsed.getHost();
        if (TextUtils.isEmpty(title)) return null;
        Bitmap favicon = ChromeUiDiscovery.currentFavicon(
                tab, activity.getClassLoader());
        if (favicon == null) {
            // Direct Tab.getFavicon is not present in Chromium 158: the image
            // lives in a separate TabFavicon user-data helper, whose R8
            // descriptor is resolved once per Chrome update.
            favicon = callBitmap(tab, "getFavicon");
        }
        return new Page(url, title, favicon, verifiedOffTheRecord(tab), tab);
    }

    private static Object findActiveTab(Activity activity) {
        // First try Chromium's ChromeActivity#getActivityTab API, if R8 kept
        // its name. ChromeActivity sits in the superclass chain of the
        // manifest-registered ChromeTabbedActivity.
        for (Class<?> cls = activity.getClass(); cls != null; cls = cls.getSuperclass()) {
            try {
                Method method = cls.getDeclaredMethod("getActivityTab");
                if (method.getParameterCount() != 0) continue;
                method.setAccessible(true);
                Object tab = method.invoke(activity);
                if (tab != null) return tab;
            } catch (Throwable ignored) {}
        }

        // If the method is R8-renamed, locate the ActivityTabProvider using
        // Java's stable java.util.function.Supplier interface. Verify the
        // returned object exposes a genuine Chrome GURL before accepting it.
        for (Class<?> cls = activity.getClass(); cls != null; cls = cls.getSuperclass()) {
            for (Field field : cls.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())
                        || !Supplier.class.isAssignableFrom(field.getType())) continue;
                try {
                    field.setAccessible(true);
                    Object supplier = field.get(activity);
                    if (!(supplier instanceof Supplier)) continue;
                    Object candidate = ((Supplier<?>) supplier).get();
                    if (candidate != null && hasGurlGetter(candidate.getClass())) {
                        return candidate;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static boolean hasGurlGetter(Class<?> cls) {
        for (Method m : cls.getMethods()) {
            if (m.getParameterCount() == 0
                    && m.getReturnType().getName().equals("org.chromium.url.GURL")) {
                return true;
            }
        }
        return false;
    }

    private static String getTabUrl(Object tab, String displayed) {
        try {
            Method exact = tab.getClass().getMethod("getUrl");
            Object value = exact.invoke(tab);
            String url = getGurlSpec(value);
            if (validUrl(url)) return url;
        } catch (Throwable ignored) {}

        // Structural fallback: inspect only zero-arg GURL-returning getters.
        // Some return the original/committed URL instead; reject an ambiguous
        // set rather than copying a potentially different page.
        List<String> candidates = new ArrayList<>();
        for (Method method : tab.getClass().getMethods()) {
            if (method.getParameterCount() != 0
                    || !method.getReturnType().getName()
                        .equals("org.chromium.url.GURL")) continue;
            try {
                String url = getGurlSpec(method.invoke(tab));
                if (validUrl(url) && !candidates.contains(url)) {
                    candidates.add(url);
                }
            } catch (Throwable ignored) {}
        }
        if (candidates.size() == 1) return candidates.get(0);
        if (candidates.size() > 1 && !TextUtils.isEmpty(displayed)) {
            String expected = displayed.replace("https://", "")
                    .replace("http://", "").replace("www.", "");
            List<String> matching = new ArrayList<>();
            for (String url : candidates) {
                String host = Uri.parse(url).getHost();
                if (host != null && expected.contains(host.replace("www.", ""))) {
                    matching.add(url);
                }
            }
            if (matching.size() == 1) return matching.get(0);
        }
        return null;
    }

    static String getGurlSpec(Object gurl) {
        if (gurl == null) return null;
        try {
            Method method = gurl.getClass().getMethod("getSpec");
            Object v = method.invoke(gurl);
            if (v instanceof String) return (String) v;
        } catch (Throwable ignored) {}

        // JNI-backed GURL stores the normalized spec in a String field.
        for (Field field : gurl.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())
                    || field.getType() != String.class) continue;
            try {
                field.setAccessible(true);
                Object value = field.get(gurl);
                if (value instanceof String && validUrl((String) value)) {
                    return (String) value;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    static boolean validUrl(String url) {
        if (url == null || url.length() < 10) return false;
        try {
            Uri uri = Uri.parse(url);
            return ("https".equalsIgnoreCase(uri.getScheme())
                    || "http".equalsIgnoreCase(uri.getScheme()))
                    && !TextUtils.isEmpty(uri.getHost());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Boolean verifiedOffTheRecord(Object tab) {
        if (tab == null) return null;
        Boolean direct = callBoolean(tab, "isOffTheRecord");
        if (direct != null) return direct;
        // Profile.isOffTheRecord is defined by the actual OTR profile ID,
        // not the visual incognito theme. Never infer regular from a color.
        try {
            for (Method method : tab.getClass().getMethods()) {
                if (method.getParameterCount() != 0 || Modifier.isStatic(method.getModifiers())
                        || !"org.chromium.chrome.browser.profiles.Profile".equals(
                            method.getReturnType().getName())) continue;
                Object profile = method.invoke(tab);
                if (profile == null) continue;
                Boolean off = callBoolean(profile, "isOffTheRecord");
                if (off != null) return off;
                for (Field field : profile.getClass().getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || !field.getType().getName().equals(
                            "org.chromium.chrome.browser.profiles.OtrProfileId")) continue;
                    field.setAccessible(true);
                    return field.get(profile) != null;
                }
            }
        } catch (Throwable ignored) {}
        // Unknown is intentionally not treated as a regular profile.
        return null;
    }

    private static Boolean callBoolean(Object object, String method) {
        try {
            Object result = object.getClass().getMethod(method).invoke(object);
            return result instanceof Boolean ? (Boolean) result : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String callString(Object object, String method) {
        try {
            Object result = object.getClass().getMethod(method).invoke(object);
            return result instanceof String ? (String) result : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bitmap callBitmap(Object object, String method) {
        try {
            Object result = object.getClass().getMethod(method).invoke(object);
            return result instanceof Bitmap ? (Bitmap) result : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Activity activityFor(Context context) {
        Context current = context;
        for (int i = 0; i < 12 && current != null; i++) {
            if (current instanceof Activity) return (Activity) current;
            if (!(current instanceof ContextWrapper)) break;
            current = ((ContextWrapper) current).getBaseContext();
        }
        return null;
    }

    private static void removeCard(CardSession session) {
        try {
            if (session.dropdown != null && session.layoutObserver != null
                    && session.dropdown.getViewTreeObserver().isAlive()) {
                session.dropdown.getViewTreeObserver()
                        .removeOnPreDrawListener(session.layoutObserver);
            }
            session.layoutObserver = null;
            if (session.dropdown != null && session.card != null) {
                ViewGroup list = session.dropdown;
                int expected = session.baselineTopPadding + session.reservedHeight;
                if (list.getPaddingTop() == expected) {
                    list.setPaddingRelative(list.getPaddingStart(),
                            session.baselineTopPadding,
                            list.getPaddingEnd(), list.getPaddingBottom());
                }
            }
            if (session.card != null && session.card.getParent() instanceof ViewGroup) {
                ((ViewGroup) session.card.getParent()).removeView(session.card);
            }
        } catch (Throwable e) {
            XposedBridge.log("Current-page card cleanup failed", e);
        }
        session.card = null;
        session.pageIcon = null;
        session.clipboardCard = null;
        session.mostVisited = null;
        session.dropdown = null;
        session.suggestionContainer = null;
        session.cardHeight = 0;
        session.reservedHeight = 0;
    }

    private static int themeColor(Context context, int attribute, int fallback) {
        try {
            TypedValue value = new TypedValue();
            if (context.getTheme().resolveAttribute(attribute, value, true)
                    && value.type >= TypedValue.TYPE_FIRST_COLOR_INT
                    && value.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                return value.data;
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private CurrentPageCardFix() {}
}
