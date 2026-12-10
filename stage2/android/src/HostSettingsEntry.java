package dev.amautomix.diagnostics;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import io.github.libxposed.api.XposedInterface;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/** Injects a native "AutoMix" category row at the top of Apple Music's Compose
 *  Settings screen (7.0.3 build 1626 and 7.1.0-beta build 1629). Uses its own
 *  InvocationHandler identity so it coexists cleanly with AM++'s "AM++" entry. */
final class HostSettingsEntry {
    static final String EXTRA_FROM_HOST = "amautomix.from_host";
    static final String EXTRA_HOST_NIGHT_MODE = "amautomix.host_night_mode";

    private static final String MODULE_PACKAGE = "dev.amautomix.experimental";
    private static final String SETTINGS_ACTIVITY = "dev.amautomix.diagnostics.SettingsActivity";
    private static final String FRAGMENT_CLASS = "com.apple.android.music.settings2.fragment.SettingsFragment";
    private static final String VIEW_MODEL_CLASS = "com.apple.android.music.settings2.model.SettingsViewModel";
    private static final String CATEGORY_CLASS = "com.apple.android.music.settings2.model.b$a";
    private static final String ACTION_CLASS = "com.apple.android.music.settings2.model.b$b$b";
    private static final String UNIT_CLASS = "kotlin.Unit";

    private HostSettingsEntry() {}

    static void install(XposedInterface xposed, ClassLoader loader, long build,
                        EmbeddedSettingsDialog.Bridge bridge, Consumer<String> log) {
        try {
            String viewModelMethodName;
            String composerClassName;
            String artworkClassName;
            String callbackClassName;
            if (build == 1631L) {
                viewModelMethodName = "C1";
                composerClassName = "r94";
                artworkClassName = "fjg";
                callbackClassName = "go8";
            } else if (build == 1629L) {
                viewModelMethodName = "C1";
                composerClassName = "y84";
                artworkClassName = "cig";
                callbackClassName = "um8";
            } else {
                viewModelMethodName = "t1";
                composerClassName = "z0.n";
                artworkClassName = "Sa.M";
                callbackClassName = "oi.a";
            }

            Class<?> fragmentClass = Class.forName(FRAGMENT_CLASS, false, loader);
            Class<?> viewModelClass = Class.forName(VIEW_MODEL_CLASS, false, loader);
            Class<?> categoryClass = Class.forName(CATEGORY_CLASS, false, loader);
            Class<?> actionClass = Class.forName(ACTION_CLASS, false, loader);
            Class<?> artworkClass = Class.forName(artworkClassName, false, loader);
            Class<?> callbackClass = Class.forName(callbackClassName, false, loader);
            Class<?> composerClass = Class.forName(composerClassName, false, loader);
            Class<?> unitClass = Class.forName(UNIT_CLASS, false, loader);

            Method getViewModel = fragmentClass.getDeclaredMethod(viewModelMethodName);
            getViewModel.setAccessible(true);
            Method getActivity = inherited(fragmentClass, "getActivity");
            Method getView = inherited(fragmentClass, "getView");
            Method compose = fragmentClass.getDeclaredMethod("PageContent", composerClass, int.class);
            compose.setAccessible(true);
            Method onViewCreated = inherited(fragmentClass, "onViewCreated", View.class, Bundle.class);
            Method onResume = inherited(fragmentClass, "onResume");
            Method onDestroyView = inherited(fragmentClass, "onDestroyView");
            Method preferenceItems = findPreferenceItemsMethod(viewModelClass);
            if (preferenceItems == null) {
                log.accept("tahoe-host-settings-unavailable build=" + build + " reason=no-getPreferenceItems");
                return;
            }
            preferenceItems.setAccessible(true);

            Field unitField = unitClass.getDeclaredField("a");
            unitField.setAccessible(true);
            Object unit = unitField.get(null);
            if (unit == null) {
                log.accept("tahoe-host-settings-unavailable build=" + build + " reason=null-unit");
                return;
            }

            Field categoryItems = categoryClass.getDeclaredField("c");
            categoryItems.setAccessible(true);
            Field actionCallback = actionClass.getDeclaredField("j");
            actionCallback.setAccessible(true);

            Constructor<?> categoryCtor = categoryClass.getDeclaredConstructor(
                    String.class, List.class, CharSequence.class, int.class);
            categoryCtor.setAccessible(true);
            Constructor<?> actionCtor = actionClass.getDeclaredConstructor(
                    String.class, String.class, boolean.class, String.class,
                    artworkClass, callbackClass, int.class);
            actionCtor.setAccessible(true);

            Runtime runtime = new Runtime(
                    loader, fragmentClass, getViewModel, getActivity, getView,
                    categoryCtor, actionCtor, callbackClass, unit, categoryItems, actionCallback, bridge, log);

            xposed.hook(preferenceItems).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object original = chain.proceed();
                Object receiver = chain.getThisObject();
                return receiver != null ? runtime.transform(receiver, original) : original;
            });
            xposed.hook(compose).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object receiver = chain.getThisObject();
                if (receiver != null) runtime.bind(receiver);
                return chain.proceed();
            });
            xposed.hook(onViewCreated).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                Object receiver = chain.getThisObject();
                if (receiver != null && fragmentClass.isInstance(receiver)) runtime.bind(receiver);
                return result;
            });
            xposed.hook(onResume).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                Object receiver = chain.getThisObject();
                if (receiver != null && fragmentClass.isInstance(receiver)) runtime.bind(receiver);
                return result;
            });
            xposed.hook(onDestroyView).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object receiver = chain.getThisObject();
                if (receiver != null && fragmentClass.isInstance(receiver)) runtime.unbind(receiver);
                return chain.proceed();
            });

            log.accept("tahoe-host-settings-ready build=" + build + " vm=" + viewModelMethodName);
        } catch (Throwable failure) {
            log.accept("tahoe-host-settings-unavailable build=" + build
                    + " reason=" + failure.getClass().getSimpleName() + ":" + failure.getMessage());
        }
    }

    private static Method findPreferenceItemsMethod(Class<?> viewModelClass) {
        for (Method m : viewModelClass.getDeclaredMethods()) {
            if ("getPreferenceItems".equals(m.getName())
                    && !Modifier.isStatic(m.getModifiers())
                    && m.getReturnType() == List.class) {
                return m;
            }
        }
        return null;
    }

    private static Method inherited(Class<?> type, String name, Class<?>... params) throws NoSuchMethodException {
        for (Class<?> cur = type; cur != null; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {}
        }
        throw new NoSuchMethodException(type.getName() + "#" + name);
    }

    private static final class Session {
        final WeakReference<Object> fragment;
        final WeakReference<Object> viewModel;
        boolean active = true;
        Object category;

        Session(Object fragment, Object viewModel) {
            this.fragment = new WeakReference<>(fragment);
            this.viewModel = new WeakReference<>(viewModel);
        }
    }

    private static final class AutoMixEntryCallback implements InvocationHandler {
        private final Object unit;
        private final Runnable onOpen;

        AutoMixEntryCallback(Object unit, Runnable onOpen) {
            this.unit = unit;
            this.onOpen = onOpen;
        }

        @Override public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            int count = method.getParameterCount();
            if ("invoke".equals(name) && count == 0) {
                try {
                    onOpen.run();
                } catch (Throwable ignored) {}
                return unit;
            }
            if ("equals".equals(name) && count == 1) {
                return proxy == (args != null ? args[0] : null);
            }
            if ("hashCode".equals(name) && count == 0) {
                return System.identityHashCode(proxy);
            }
            if ("toString".equals(name) && count == 0) {
                return "amautomix_embedded_settings_entry";
            }
            return null;
        }
    }

    private static final class Runtime {
        private final ClassLoader loader;
        private final Class<?> fragmentClass;
        private final Method getViewModel;
        private final Method getActivity;
        private final Method getView;
        private final Constructor<?> categoryCtor;
        private final Constructor<?> actionCtor;
        private final Class<?> callbackClass;
        private final Object unit;
        private final Field categoryItems;
        private final Field actionCallback;
        private final EmbeddedSettingsDialog.Bridge bridge;
        private final Consumer<String> log;
        private final WeakHashMap<Object, Session> fragments = new WeakHashMap<>();
        private final WeakHashMap<Object, Session> viewModels = new WeakHashMap<>();

        Runtime(
                ClassLoader loader,
                Class<?> fragmentClass,
                Method getViewModel,
                Method getActivity,
                Method getView,
                Constructor<?> categoryCtor,
                Constructor<?> actionCtor,
                Class<?> callbackClass,
                Object unit,
                Field categoryItems,
                Field actionCallback,
                EmbeddedSettingsDialog.Bridge bridge,
                Consumer<String> log) {
            this.loader = loader;
            this.fragmentClass = fragmentClass;
            this.getViewModel = getViewModel;
            this.getActivity = getActivity;
            this.getView = getView;
            this.categoryCtor = categoryCtor;
            this.actionCtor = actionCtor;
            this.callbackClass = callbackClass;
            this.unit = unit;
            this.categoryItems = categoryItems;
            this.actionCallback = actionCallback;
            this.bridge = bridge;
            this.log = log;
        }

        synchronized void bind(Object fragment) {
            if (!fragmentClass.isInstance(fragment)) return;
            try {
                Object viewModel = getViewModel.invoke(fragment);
                if (viewModel == null) return;
                Session old = fragments.get(fragment);
                if (old != null && old.active && old.viewModel.get() == viewModel) return;
                unbind(fragment);
                Session prev = viewModels.get(viewModel);
                if (prev != null) {
                    prev.active = false;
                    Object prevFrag = prev.fragment.get();
                    if (prevFrag != null && fragments.get(prevFrag) == prev) {
                        fragments.remove(prevFrag);
                    }
                }
                Session session = new Session(fragment, viewModel);
                session.category = createCategory(() -> {
                    Object current;
                    synchronized (Runtime.this) {
                        current = session.active ? session.fragment.get() : null;
                        if (current != null && fragments.get(current) != session) current = null;
                    }
                    if (current != null) openSettings(current);
                });
                fragments.put(fragment, session);
                viewModels.put(viewModel, session);
            } catch (Throwable ignored) {}
        }

        synchronized void unbind(Object fragment) {
            Session session = fragments.remove(fragment);
            if (session == null) return;
            session.active = false;
            Object vm = session.viewModel.get();
            if (vm != null && viewModels.get(vm) == session) {
                viewModels.remove(vm);
            }
        }

        synchronized Object transform(Object viewModel, Object original) {
            Session session = viewModels.get(viewModel);
            if (session == null || !session.active || session.fragment.get() == null || session.category == null) {
                return original;
            }
            if (!(original instanceof List<?> items) || items.isEmpty()) return original;
            ArrayList<Object> updated = new ArrayList<>(items.size() + 1);
            updated.add(session.category);
            for (Object item : items) {
                if (!isOwnCategory(item)) {
                    updated.add(item);
                }
            }
            return updated;
        }

        private Object createCategory(Runnable onOpen) throws Exception {
            Object callback = Proxy.newProxyInstance(
                    loader, new Class<?>[]{callbackClass}, new AutoMixEntryCallback(unit, onOpen));
            Object action = actionCtor.newInstance("And-Mix", null, false, null, null, callback, 0x17a);
            return categoryCtor.newInstance(null, Collections.singletonList(action), null, 0x3b);
        }

        private boolean isOwnCategory(Object value) {
            if (value == null || !categoryItems.getDeclaringClass().isInstance(value)) return false;
            try {
                Object rowsObj = categoryItems.get(value);
                if (!(rowsObj instanceof List<?> rows) || rows.size() != 1) return false;
                Object row = rows.get(0);
                if (row == null || !actionCallback.getDeclaringClass().isInstance(row)) return false;
                Object cb = actionCallback.get(row);
                return cb != null
                        && Proxy.isProxyClass(cb.getClass())
                        && Proxy.getInvocationHandler(cb) instanceof AutoMixEntryCallback;
            } catch (Throwable ignored) {
                return false;
            }
        }

        private void openSettings(Object fragment) {
            try {
                if (getView.invoke(fragment) == null) return;
                Object actObj = getActivity.invoke(fragment);
                if (!(actObj instanceof Activity activity)) return;
                if (activity.isFinishing() || activity.isDestroyed()) return;
                try {
                    android.content.Intent couiIntent = new android.content.Intent()
                            .setClassName("dev.amautomix.experimental",
                                    SETTINGS_ACTIVITY)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    activity.startActivity(couiIntent);
                    log.accept("tahoe-host-settings-opened mode=coui-page");
                    return;
                } catch (Throwable ignored) {
                    // Fallback to in-process dialog if activity launch is restricted.
                }
                EmbeddedSettingsDialog.show(activity, bridge);
                log.accept("tahoe-host-settings-opened mode=embedded");
            } catch (Throwable failure) {
                log.accept("tahoe-host-settings-open-failed reason="
                        + failure.getClass().getSimpleName() + ":" + failure.getMessage());
            }
        }
    }
}
