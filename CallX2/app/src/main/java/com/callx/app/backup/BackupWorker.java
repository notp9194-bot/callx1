package com.callx.app.backup;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.auth.FirebaseAuth;
import java.util.concurrent.TimeUnit;

public class BackupWorker extends Worker {
    public BackupWorker(@NonNull Context c, @NonNull WorkerParameters p) { super(c, p); }

    @NonNull @Override public Result doWork() {
        try {
            Context c = getApplicationContext();
            SharedPreferences p = BackupEngine.prefs(c);
            if (FirebaseAuth.getInstance().getCurrentUser() == null
                    || !BackupEngine.uid().equals(p.getString("uid", ""))) return Result.success();
            AuthorizationResult auth = Tasks.await(Identity.getAuthorizationClient(c)
                    .authorize(BackupEngine.authRequest()), 30, TimeUnit.SECONDS);
            if (auth.hasResolution() || auth.getAccessToken() == null) return Result.success(); // needs the user
            BackupEngine.backup(c, auth.getAccessToken(),
                    Base64.decode(p.getString("key", ""), Base64.NO_WRAP),
                    Base64.decode(p.getString("salt", ""), Base64.NO_WRAP), true);
            return Result.success();
        } catch (IllegalStateException e) {
            return Result.success();
        } catch (Exception e) {
            return getRunAttemptCount() < 3 ? Result.retry() : Result.success();
        }
    }
}
