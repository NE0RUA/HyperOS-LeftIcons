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

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        ReflectHook.moduleInst = this;
        processName = param.getProcessName();
        ReflectHook.logI("[init] module v1.0.14 loaded in process: " + processName);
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

        try {
            LeftIconsHook.install(
                    param.getClassLoader(),
                    leftSlots,
                    Prefs.readNative(prefs),
                    Prefs.readIslandHideBig5g(prefs),
                    Prefs.readHotspotHideOnIsland(prefs)
            );
        } catch (Throwable t) {
            ReflectHook.logE("[init] LeftIconsHook.install failed", t);
        }
    }
}
