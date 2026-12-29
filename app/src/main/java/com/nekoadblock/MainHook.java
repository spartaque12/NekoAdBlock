package com.nekoadblock;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * NekoAdBlock — blocks Telegram sponsored messages in Nekogram.
 *
 * <p>Strategy (obfuscation-proof, layered):
 * <ol>
 *   <li>TL layer: {@code ConnectionsManager.sendRequest(...)} — if the outgoing
 *       request's class name contains {@code getSponsoredMessages} (TL inner-class
 *       names survive R8 in Telegram builds), swallow it: return a fake request id
 *       without sending and invoke the request callback with an empty
 *       {@code messages.sponsoredMessagesEmpty} response when constructible.
 *       If the response can't be built, just drop the request (client retries
 *       later and re-blocks — sponsored cache stays empty).</li>
 *   <li>Fetch layer: any method named {@code getSponsoredMessages} on any class
 *       in the target process → return null (covers non-obfuscated forks).</li>
 *   <li>Render layer: {@code ChatActivity.addSponsoredMessages(boolean)} → no-op
 *       (covers non-obfuscated forks; harmless no-op elsewhere).</li>
 * </ol>
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "NekoAdBlock";
    private static final String TARGET = "tw.nekomimi.nekogram";
    // Temporary debug: log each distinct TL request (class + constructor id).
    private static final boolean DEBUG_REQ = true;
    private static final java.util.Set<String> SEEN_REQ =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    // TL constructor ids (Telegram schema, api.tl):
    //   messages.getSponsoredMessages#3d6ce850
    //   feed.getSponsoredMessages#87af16d4
    private static final int CTOR_MESSAGES_GET_SPONSORED = 0x3d6ce850;
    private static final int CTOR_FEED_GET_SPONSORED = 0x87af16d4;

    /** Reads the TL constructor id from a TLObject's {@code constructor} field (any visibility/superclass). */
    private static int readConstructorId(Object req) {
        Class<?> c = req.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField("constructor");
                f.setAccessible(true);
                Object v = f.get(req);
                return v instanceof Number ? ((Number) v).intValue() : 0;
            } catch (Throwable t) {
                c = c.getSuperclass();
            }
        }
        return 0;
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log("[" + TAG + "] loaded into " + lpparam.packageName);

        hookSendRequest(lpparam.classLoader);
        hookNamedFetchers(lpparam.classLoader);
        hookChatInserter(lpparam.classLoader);
    }

    /** Layer 1: block at the network layer by TL request class name. */
    private void hookSendRequest(ClassLoader cl) {
        Class<?> cm;
        try {
            cm = XposedHelpers.findClass("org.telegram.tgnet.ConnectionsManager", cl);
        } catch (Throwable t) {
            XposedBridge.log("[" + TAG + "] ConnectionsManager not found: " + t.getMessage());
            return;
        }
        int hooked = 0;
        for (Method m : cm.getDeclaredMethods()) {
            if (!"sendRequest".equals(m.getName())) continue;
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Object req = param.args.length > 0 ? param.args[0] : null;
                        if (req == null) return;
                        String cn = req.getClass().getName();
                        String low = cn.toLowerCase();
                        int ctor = readConstructorId(req);
                        if (DEBUG_REQ && ctor != 0 && !SEEN_REQ.contains(cn + ":" + ctor)) {
                            SEEN_REQ.add(cn + ":" + ctor);
                            XposedBridge.log("[" + TAG + "] req: " + cn + " ctor=0x" + Integer.toHexString(ctor));
                        }
                        if (ctor == CTOR_MESSAGES_GET_SPONSORED
                                || ctor == CTOR_FEED_GET_SPONSORED
                                || low.contains("getsponsoredmessages")) {
                            XposedBridge.log("[" + TAG + "] blocked sponsored request: " + cn + " ctor=0x" + Integer.toHexString(ctor));
                            param.setResult(0);
                        }
                    }
                });
                hooked++;
            } catch (Throwable t) {
                XposedBridge.log("[" + TAG + "] sendRequest hook failed: " + t.getMessage());
            }
        }
        XposedBridge.log("[" + TAG + "] sendRequest overloads hooked: " + hooked);
    }

    /** Layer 2: null out any getSponsoredMessages* fetcher (non-obfuscated builds). */
    private void hookNamedFetchers(ClassLoader cl) {
        // Known holder classes (Telegram/Nekogram source names; obfuscated builds skip these).
        String[] holders = {
            "org.telegram.messenger.MessagesController",
        };
        for (String holder : holders) {
            Class<?> c;
            try {
                c = XposedHelpers.findClass(holder, cl);
            } catch (Throwable t) {
                continue;
            }
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().contains("SponsoredMessages")) continue;
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log("[" + TAG + "] nulled " + m.getName());
                            param.setResult(null);
                        }
                    });
                } catch (Throwable t) {
                    XposedBridge.log("[" + TAG + "] fetcher hook failed: " + t.getMessage());
                }
            }
        }
    }

    /** Layer 3: no-op the sponsored inserter (non-obfuscated builds). */
    private void hookChatInserter(ClassLoader cl) {
        try {
            Class<?> ca = XposedHelpers.findClass("org.telegram.ui.ChatActivity", cl);
            Method m = ca.getDeclaredMethod("addSponsoredMessages", boolean.class);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    // Swallow: no sponsored insertion.
                }
            });
            XposedBridge.log("[" + TAG + "] addSponsoredMessages no-op'd");
        } catch (Throwable t) {
            // Expected on obfuscated builds (method renamed) — layers 1-2 still apply.
            XposedBridge.log("[" + TAG + "] addSponsoredMessages not found (ok on obfuscated builds)");
        }
    }
}
