package com.callx.app.conversation;

import androidx.paging.PagingData;
import androidx.paging.PagingDataTransforms;
import com.callx.app.models.Message;
import java.util.ArrayList;
import java.util.List;

/** v1524: date separator rows for screens outside this package (group chat). Same rows and cached labels as 1:1. */
public final class DaySeparators {
    private DaySeparators() {}

    private static boolean differentDay(Message before, Message after) {
        return before == null || before.timestamp == null || after.timestamp == null
                || PagingDateLabels.dayKeyOf(before) != PagingDateLabels.dayKeyOf(after);
    }

    private static Message separator(Message before, Message after) {
        final long key = after.timestamp != null ? PagingDateLabels.dayKeyOf(after) : PagingDateLabels.dayKey(0L);
        return PagingDateLabels.separatorFor(key, after.timestamp != null ? after.timestamp : 0L,
                before != null ? before.timestamp : null);
    }

    public static PagingData<Message> insert(PagingData<Message> data) {
        PagingDateLabels.refresh();
        return PagingDataTransforms.insertSeparators(data, Runnable::run,
                (before, after) -> after != null && differentDay(before, after) ? separator(before, after) : null);
    }

    /** In-memory version for the instant cached first paint. */
    public static List<Message> insert(List<Message> ascMessages) {
        PagingDateLabels.refresh();
        final List<Message> out = new ArrayList<>(ascMessages.size() + 4);
        Message prev = null;
        for (Message m : ascMessages) {
            if (differentDay(prev, m)) out.add(separator(prev, m));
            out.add(m);
            prev = m;
        }
        return out;
    }
}
