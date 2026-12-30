package com.callx.app.activities;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

public class ShareJobWorker extends Worker {
    public ShareJobWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        final String id = getInputData().getString("job");
        // A job older than a day is given up inside run(), so retrying cannot go on for ever.
        return id == null || ShareJobs.run(getApplicationContext(), id) ? Result.success() : Result.retry();
    }
}
