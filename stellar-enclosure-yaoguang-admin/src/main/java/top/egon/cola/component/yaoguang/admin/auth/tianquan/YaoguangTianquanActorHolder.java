package top.egon.cola.component.yaoguang.admin.auth.tianquan;

/**
 * Request-scoped ThreadLocal holding the verified {@link YaoguangTianquanActor} and raw bearer token
 * so workspace services can evaluate RBAC3 data scopes and query Tianquan ACL principals cleanly.
 */
public final class YaoguangTianquanActorHolder {

    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    private YaoguangTianquanActorHolder() {}

    public static void set(YaoguangTianquanActor actor, String rawBearerToken) {
        CURRENT.set(new Context(actor, rawBearerToken));
    }

    public static YaoguangTianquanActor currentActor() {
        Context ctx = CURRENT.get();
        return ctx == null ? null : ctx.actor();
    }

    public static String currentToken() {
        Context ctx = CURRENT.get();
        return ctx == null ? null : ctx.rawBearerToken();
    }

    public static void clear() {
        CURRENT.remove();
    }

    private record Context(YaoguangTianquanActor actor, String rawBearerToken) {}
}
