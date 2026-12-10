package com.kumu7y.biligate;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Process;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam;

import java.lang.reflect.Method;
import java.util.regex.Pattern;

public class MainHook extends XposedModule {

    private static final String TAG = "BiliRedirect";
    private static final Pattern MATCH = Pattern.compile("(bilibili\\.com|b23\\.tv)", Pattern.CASE_INSENSITIVE);
    private static final String FROM_PKG = "tv.danmaku.bili";
    private static final String TO_PKG = "com.bilibili.app.in";
    private static final String QQ_PKG = "com.tencent.mobileqq";

    public MainHook() {
        super();
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log(3, TAG, "loaded into " + param.getProcessName());
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        hookSystemServer(param.getClassLoader());
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        String pkg = param.getPackageName();
        switch (pkg) {
            case "com.oplus.metis":
            case "com.coloros.colordirectservice":
                hookMetis(param);
                break;
            default:
                return;
        }
        log(3, TAG, "hooking " + pkg);
    }

    /* ---------------- ColorOS 剪贴板推荐链路 ---------------- */

    private void hookMetis(PackageLoadedParam param) {
        ClassLoader cl = param.getDefaultClassLoader();
        try {
            Class<?> ad = cl.loadClass("com.oplus.textintent.distribution.bean.ActionData");
            Method parse = ad.getDeclaredMethod("parse", Context.class);
            parse.setAccessible(true);
            Method getText = ad.getMethod("getText");
            Method setText = ad.getMethod("setText", String.class);
            hook(parse).intercept(chain -> {
                Object self = chain.getThisObject();
                String text = (String) getText.invoke(self);
                if (text != null && text.contains(FROM_PKG) && MATCH.matcher(text).find()) {
                    setText.invoke(self, text.replace(FROM_PKG, TO_PKG));
                    log(3, TAG, "metis: platform rewritten -> " + TO_PKG);
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            log(6, TAG, "hookActionData failed: " + t);
        }
        try {
            Class<?> pu = cl.loadClass("com.oplus.textintent.common.utils.PackageUtil");
            Method isInstalled = pu.getDeclaredMethod("isInstalled", Context.class, String.class);
            isInstalled.setAccessible(true);
            hook(isInstalled).intercept(chain -> {
                Object[] args = chain.getArgs().toArray();
                if (FROM_PKG.equals(args[1])) {
                    args[1] = TO_PKG;
                    log(3, TAG, "metis: isInstalled redirected -> " + TO_PKG);
                }
                return chain.proceed(args);
            });
        } catch (Throwable t) {
            log(6, TAG, "hookPackageUtil failed: " + t);
        }
    }

    /* ---------------- QQ 小程序"打开App"链路(system_server 侧,零 QQ 注入) ----------------
     * shortcut: 依赖 Android 17 IPackageManagerBase / ActivityTaskManagerService 内部签名,跨大版本升级时需复核。
     * 严格限定调用方为 com.tencent.mobileqq,避免影响软件商店/安装器查询国内版。
     */
    private void hookSystemServer(ClassLoader cl) {
        try {
            Class<?> ipmb = cl.loadClass("com.android.server.pm.IPackageManagerBase");
            Method getPackagesForUid = ipmb.getDeclaredMethod("getPackagesForUid", int.class);
            getPackagesForUid.setAccessible(true);

            for (String name : new String[]{"getPackageInfo", "getApplicationInfo"}) {
                Method m = ipmb.getDeclaredMethod(name, String.class, long.class, int.class);
                m.setAccessible(true);
                hook(m).intercept(chain -> {
                    boolean rewrite = false;
                    try {
                        rewrite = FROM_PKG.equals(chain.getArg(0))
                                && isQQCaller(chain.getThisObject(), getPackagesForUid);
                    } catch (Throwable t) {
                        log(6, TAG, "sys pm query check failed: " + t);
                    }
                    if (rewrite) {
                        Object[] args = chain.getArgs().toArray();
                        args[0] = TO_PKG;
                        log(3, TAG, "sys: pm query redirected -> " + TO_PKG);
                        return chain.proceed(args);
                    }
                    return chain.proceed();
                });
            }

            for (String name : new String[]{"resolveIntent", "queryIntentActivities"}) {
                Method m = ipmb.getDeclaredMethod(name, Intent.class, String.class, long.class, int.class);
                m.setAccessible(true);
                hook(m).intercept(chain -> {
                    try {
                        Intent intent = (Intent) chain.getArg(0);
                        if (targetsFromPkg(intent) && isQQCaller(chain.getThisObject(), getPackagesForUid)) {
                            rewriteIntent(intent);
                            log(3, TAG, "sys: pm intent redirected -> " + TO_PKG);
                        }
                    } catch (Throwable t) {
                        log(6, TAG, "sys pm intent check failed: " + t);
                    }
                    return chain.proceed();
                });
            }
            log(3, TAG, "sys: pm hooked");
        } catch (Throwable t) {
            log(6, TAG, "hookSystemServer pm failed: " + t);
        }

        try {
            Class<?> atms = cl.loadClass("com.android.server.wm.ActivityTaskManagerService");
            int hooked = 0;
            for (Method m : atms.getDeclaredMethods()) {
                if (!"startActivityAsUser".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                // 仅挂 13 参内部收口重载(末参 boolean validateIncomingUser),避免 12 参转发时重复触发
                if (ps.length >= 13 && ps[1] == String.class && ps[3] == Intent.class
                        && ps[ps.length - 1] == boolean.class) {
                    m.setAccessible(true);
                    hook(m).intercept(chain -> {
                        try {
                            if (QQ_PKG.equals(chain.getArg(1))) {
                                Intent intent = (Intent) chain.getArg(3);
                                if (targetsFromPkg(intent)) {
                                    rewriteIntent(intent);
                                    log(3, TAG, "sys: startActivity redirected -> " + TO_PKG);
                                }
                            }
                        } catch (Throwable t) {
                            log(6, TAG, "sys startActivity check failed: " + t);
                        }
                        return chain.proceed();
                    });
                    hooked++;
                }
            }
            if (hooked == 0) {
                log(6, TAG, "sys: startActivityAsUser not found");
            } else {
                log(3, TAG, "sys: atms hooked (" + hooked + ")");
            }
        } catch (Throwable t) {
            log(6, TAG, "hookSystemServer atms failed: " + t);
        }
    }

    private static boolean isQQCaller(Object pmBase, Method getPackagesForUid) throws Exception {
        int uid = Binder.getCallingUid();
        if (uid < Process.FIRST_APPLICATION_UID) return false;
        String[] pkgs = (String[]) getPackagesForUid.invoke(pmBase, uid);
        if (pkgs == null) return false;
        for (String p : pkgs) {
            if (QQ_PKG.equals(p)) return true;
        }
        return false;
    }

    private static boolean targetsFromPkg(Intent intent) {
        if (intent == null) return false;
        if (FROM_PKG.equals(intent.getPackage())) return true;
        ComponentName cn = intent.getComponent();
        return cn != null && FROM_PKG.equals(cn.getPackageName());
    }

    private static void rewriteIntent(Intent intent) {
        if (FROM_PKG.equals(intent.getPackage())) {
            intent.setPackage(TO_PKG);
        }
        ComponentName cn = intent.getComponent();
        if (cn != null && FROM_PKG.equals(cn.getPackageName())) {
            intent.setComponent(new ComponentName(TO_PKG, cn.getClassName()));
        }
    }
}
