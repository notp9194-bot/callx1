package com.callx.app.db.entity;

/** v1378: 5-column projection of UserEntity for pickers (ContactsActivity) - avoids loading every column per user. */
public class UserLite {
    public String uid;
    public String name;
    public String photoUrl;
    public String thumbUrl;
    public long   avatarVersion;
}
