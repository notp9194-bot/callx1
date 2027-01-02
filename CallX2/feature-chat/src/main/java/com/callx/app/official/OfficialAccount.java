package com.callx.app.official;

/** The official account is a normal chat partner whose messages only the server writes. */
public final class OfficialAccount {
    public static final String UID = "callx_official";
    public static final String NAME = "CallX";
    public static final String TOPIC = "official_all";

    public static String chatId(String myUid) {
        return com.callx.app.utils.FirebaseUtils.getChatId(myUid, UID);
    }
}
