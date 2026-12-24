package io.github.hyperos.lefticons;

import android.content.SharedPreferences;

import java.util.HashSet;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * LSPosed (libxposed API 101) module entry point targeting com.android.systemui only.
 */
public class LeftIconsModule extends XposedModule {

    private String processName = "";
    private SharedPreferences.OnSharedPreferenceChangeListener spacingListener;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        ReflectHook.moduleInst = this;
        processName = param.getProcessName();
        ReflectHook.logI("[init] module v1.1 loaded in process: " + processName);
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!param.isFirstPackage()) return;
        if (!"com.android.systemui".equals(param.getPackageName())) return;
        if (!"com.android.systemui".equals(processName)) return;

        ReflectHook.moduleInst = this;
        ReflectHook.logI("[init] SystemUI package ready, classLoader=" + param.getClassLoader());
        SharedPreferences prefs = null;
        try {
            prefs = getRemotePreferences(Prefs.PREFS_NAME);
        } catch (Throwable t) {
            ReflectHook.logE("getRemotePreferences failed, falling back to defaults", t);
        }
        ReflectHook.debug = Prefs.readDebug(prefs);

        if (!Prefs.readEnabled(prefs)) {
            ReflectHook.logI("[init] Module disabled in settings, skipping SystemUI hooks");
            return;
        }

        HashSet<String> leftSlots = Prefs.readLeftSlots(prefs);
        if (leftSlots.isEmpty()) {
            ReflectHook.logI("[init] No left slots selected, skipping SystemUI hooks");
            return;
        }

        final int leftGapX10 = Prefs.readLeftIconGapX10(prefs);
        final int clockGapX10 = Prefs.readClockIconGapX10(prefs);
        final int offsetYX10 = Prefs.readLeftIconOffsetYX10(prefs);
        LeftIconsHook.setRemotePrefs(prefs);
        ReflectHook.logI("[spacing] init leftIconGapX10=" + leftGapX10
                + " clockIconGapX10=" + clockGapX10
                + " leftIconOffsetYX10=" + offsetYX10
                + " prefs=" + (prefs != null));
        try {
            LeftIconsHook.install(
                    param.getClassLoader(),
                    leftSlots,
                    Prefs.readNative(prefs),
                    Prefs.readIslandHideBig5g(prefs),
                    Prefs.readHotspotHideOnIsland(prefs),
                    leftGapX10,
                    clockGapX10,
                    offsetYX10
            );
        } catch (Throwable t) {
            ReflectHook.logE("[init] LeftIconsHook.install failed", t);
            return;
        }

        if (prefs != null) {
            final SharedPreferences remotePrefs = prefs;
            spacingListener = (sp, key) -> {
                if (key == null
                        || Prefs.KEY_LEFT_ICON_GAP_X10.equals(key)
                        || Prefs.KEY_CLOCK_ICON_GAP_X10.equals(key)
                        || Prefs.KEY_LEFT_ICON_OFFSET_Y_X10.equals(key)) {
                    int iconVal = Prefs.readLeftIconGapX10(remotePrefs);
                    int clockVal = Prefs.readClockIconGapX10(remotePrefs);
                    int offsetYVal = Prefs.readLeftIconOffsetYX10(remotePrefs);
                    ReflectHook.logI("[spacing] pref changed key=" + key
                            + " icon=" + iconVal + " clock=" + clockVal + " offsetY=" + offsetYVal);
                    LeftIconsHook.updateLeftSpacing(iconVal, clockVal, offsetYVal);
                }
            };
            try {
                prefs.registerOnSharedPreferenceChangeListener(spacingListener);
                ReflectHook.logI("[spacing] listener registered");
            } catch (Throwable t) {
                ReflectHook.logE("[spacing] register listener failed", t);
            }
        }
    }
}
