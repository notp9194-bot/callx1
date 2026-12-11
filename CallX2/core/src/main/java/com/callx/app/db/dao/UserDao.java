package com.callx.app.db.dao;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import com.callx.app.db.entity.UserEntity;

import java.util.List;

@Dao
public interface UserDao {

    @Query("SELECT * FROM users WHERE uid = :uid LIMIT 1")
    UserEntity getUser(String uid);

    @Query("SELECT * FROM users WHERE uid = :uid LIMIT 1")
    LiveData<UserEntity> getUserLive(String uid);

    @Query("SELECT * FROM users ORDER BY lastMessageAt DESC")
    LiveData<List<UserEntity>> getAllUsers();

    /** ContactsActivity — offline contact picker ke liye sync version */
    @androidx.annotation.WorkerThread
    @Query("SELECT * FROM users ORDER BY name ASC")
    List<UserEntity> getAllUsersSync();

    /** v1378: picker projection - only the columns the contact list needs. */
    @androidx.annotation.WorkerThread
    @Query("SELECT uid, name, photoUrl, thumbUrl, avatarVersion FROM users ORDER BY name ASC")
    List<com.callx.app.db.entity.UserLite> getAllUsersLite();

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insertUser(UserEntity user);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insertUsers(List<UserEntity> users);

    @Query("UPDATE users SET photoUrl = :url WHERE uid = :uid")
    void updatePhoto(String uid, String url);

    @Query("UPDATE users SET thumbUrl = :url WHERE uid = :uid")
    void updateThumb(String uid, String url);

    @Query("UPDATE users SET avatarVersion = :version WHERE uid = :uid")
    void updateAvatarVersion(String uid, long version);

    @Query("UPDATE users SET lastSeen = :ts WHERE uid = :uid")
    void updateLastSeen(String uid, long ts);

    @Query("UPDATE users SET fcmToken = :token WHERE uid = :uid")
    void updateFcmToken(String uid, String token);

    @Query("DELETE FROM users WHERE cachedAt < :cutoff")
    void pruneStale(long cutoff);

    @Query("SELECT COUNT(*) FROM users")
    int getUserCount();

    /** v17: Offline search — callxId se user dhundho */
    @Query("SELECT * FROM users WHERE LOWER(callxId) = LOWER(:callxId) LIMIT 5")
    List<UserEntity> searchByCallxId(String callxId);

    /** Step 3 (display swap): offline search — username se user dhundho, O(1)-ish exact match */
    @Query("SELECT * FROM users WHERE LOWER(username) = LOWER(:username) LIMIT 5")
    List<UserEntity> searchByUsername(String username);

    @Query("UPDATE users SET username = :username WHERE uid = :uid")
    void updateUsername(String uid, String username);

    /** v18: Search by username OR name (partial match) — offline multi-result.
     *  Step 3: switched off callxId (phone) and onto username as the handle
     *  users actually search/share by, matching the online Firebase query. */
    @Query("SELECT * FROM users WHERE LOWER(username) LIKE '%' || LOWER(:query) || '%' OR LOWER(name) LIKE '%' || LOWER(:query) || '%' ORDER BY name ASC LIMIT 20")
    List<UserEntity> searchByIdOrName(String query);
}
