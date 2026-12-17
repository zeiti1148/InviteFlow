package com.hmdp.utils;

public final class InviteRedisKeys {
    private InviteRedisKeys() {}

    public static String app(long id) {
        return "invite:p1:{app:" + id + "}:";
    }

    public static String stock(long app, long batch) {
        return app(app) + "batch:" + batch + ":stock";
    }

    public static String slot(long app, long user) {
        return app(app) + "user:" + user;
    }
}
