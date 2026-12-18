package ru.rasulov.common.impl.drafts;

import net.java.ao.Entity;
import net.java.ao.schema.Indexed;
import net.java.ao.schema.NotNull;
import net.java.ao.schema.StringLength;

/** One completed check. Only masked JSON and non-identifying lookup keys reach AO. */
public interface DraftRecord extends Entity {
    @Indexed
    long getRecordedAt();
    void setRecordedAt(long value);

    @Indexed
    @StringLength(64)
    String getGroupKey();
    void setGroupKey(String value);

    int getAttempt();
    void setAttempt(int value);

    @NotNull
    @StringLength(StringLength.UNLIMITED)
    String getPayload();
    void setPayload(String value);
}
