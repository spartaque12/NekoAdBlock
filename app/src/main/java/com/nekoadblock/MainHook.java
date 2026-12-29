package com.nekoadblock;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;

/**
 * NekoAdBlock — blocks Telegram ads in Nekogram.
 *
 * <ol>
 *   <li>Network layer (the one that works on R8 builds): every
 *       {@code ConnectionsManager.sendRequest} whose TL constructor id is an ad request
 *       is dropped. The callback is never called, so the client keeps waiting for that
 *       answer and shows nothing.</li>
 *   <li>Named layers for non-obfuscated forks: {@code MessagesController.getSponsoredMessages}
 *       returns null, {@code ChatActivity.addSponsoredMessages} does nothing.</li>
 * </ol>
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "NekoAdBlock";
    private static final String TARGET = "tw.nekomimi.nekogram";
    // TL constructor ids (Telegram schema)
    static final int GET_SPONSORED_MESSAGES = 0x3d6ce850; // messages.getSponsoredMessages: channels, bots, videos
    static final int FEED_GET_SPONSORED = 0x87af16d4;     // feed.getSponsoredMessages: News feed
    static final int GET_SPONSORED_PEERS = 0xb6c8c393;    // contacts.getSponsoredPeers: global search

    static boolean isAdRequest(int ctor) {
        return ctor == GET_SPONSORED_MESSAGES || ctor == FEED_GET_SPONSORED || ctor == GET_SPONSORED_PEERS;
    }

    /**
     * Reads a request's TL constructor id without relying on any class or field name.
     *
     * <p>Every TL request starts serializing with {@code stream.writeInt32(constructor)}, and Nekogram's
     * R8 rules keep NativeByteBuffer, which implements the stream interface. So: hand the request a fake
     * stream, take the first int it writes, and stop it there. Not cached per class, because R8 can merge
     * several TL classes into one.
     */
    static final class CtorReader {
        private final Class<?> buffer;
        private final java.util.Map<Class<?>, Method> serializers = new java.util.concurrent.ConcurrentHashMap<>();

        CtorReader(Class<?> nativeByteBuffer) {
            buffer = nativeByteBuffer;
        }

        private static final class Stop extends RuntimeException {
            final int value;

            Stop(int value) {
                super(null, null, false, false); // no stack trace: this runs for every request
                this.value = value;
            }
        }

        /** The {@code void serializeToStream(OutputSerializedData)} of a class, whatever it is called. */
        private Method serializer(Class<?> type) {
            Method cached = serializers.get(type);
            if (cached != null) return cached;
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    Class<?>[] p = m.getParameterTypes();
                    if (p.length == 1 && m.getReturnType() == void.class && !Modifier.isStatic(m.getModifiers())
                            && p[0].isInterface() && p[0].isAssignableFrom(buffer) && writesInts(p[0])) {
                        m.setAccessible(true);
                        serializers.put(type, m);
                        return m;
                    }
                }
            }
            return null;
        }

        private static boolean writesInts(Class<?> stream) {
            for (Method m : stream.getMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getReturnType() == void.class && p.length == 1 && p[0] == int.class) return true;
            }
            return false;
        }

        /** The constructor id, or 0 if it could not be read. */
        int read(Object request) {
            Method m = serializer(request.getClass());
            if (m == null) return 0;
            Class<?> stream = m.getParameterTypes()[0];
            Object fake = Proxy.newProxyInstance(stream.getClassLoader(), new Class<?>[]{stream}, (proxy, method, args) -> {
                throw new Stop(args != null && args.length == 1 && args[0] instanceof Integer ? (Integer) args[0] : 0);
            });
            try {
                m.invoke(request, fake);
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof Stop) return ((Stop) e.getCause()).value;
            } catch (Throwable ignored) {
            }
            return 0;
        }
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

    /** Layer 1: drop ad requests by TL constructor id. */
    private void hookSendRequest(ClassLoader cl) {
        Class<?> cm;
        CtorReader reader;
        try {
            cm = XposedHelpers.findClass("org.telegram.tgnet.ConnectionsManager", cl);
            reader = new CtorReader(XposedHelpers.findClass("org.telegram.tgnet.NativeByteBuffer", cl));
        } catch (Throwable t) {
            XposedBridge.log("[" + TAG + "] tgnet classes not found: " + t.getMessage());
            return;
        }
        java.util.concurrent.atomic.AtomicBoolean checked = new java.util.concurrent.atomic.AtomicBoolean();
        int hooked = 0;
        for (Method m : cm.getDeclaredMethods()) {
            if (!"sendRequest".equals(m.getName())) continue;
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Object req = param.args.length > 0 ? param.args[0] : null;
                        if (req == null) return;
                        int ctor = reader.read(req);
                        if (checked.compareAndSet(false, true)) {
                            // One line per start: tells at a glance whether an app update broke the module.
                            XposedBridge.log("[" + TAG + "] request ids readable: " + (ctor != 0));
                        }
                        if (isAdRequest(ctor)) {
                            XposedBridge.log("[" + TAG + "] blocked ad request 0x" + Integer.toHexString(ctor));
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
                    param.setResult(null); // skip the original
                }
            });
            XposedBridge.log("[" + TAG + "] addSponsoredMessages no-op'd");
        } catch (Throwable t) {
            // Expected on obfuscated builds (method renamed) — layers 1-2 still apply.
            XposedBridge.log("[" + TAG + "] addSponsoredMessages not found (ok on obfuscated builds)");
        }
    }
}
