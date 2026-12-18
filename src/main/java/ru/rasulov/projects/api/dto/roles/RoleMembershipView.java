package ru.rasulov.projects.api.dto.roles;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Collections;
import java.util.List;

/** Direct, group-based, unresolved and effective membership of a user in a project role. */
public class RoleMembershipView {

    public static final String EFFECTIVE_YES = "YES";
    public static final String EFFECTIVE_NO = "NO";
    public static final String EFFECTIVE_UNKNOWN = "UNKNOWN";

    @JsonProperty("direct")
    private final boolean direct;

    @JsonProperty("viaGroups")
    private final List<String> viaGroups;

    @JsonProperty("unresolvedGroups")
    private final List<String> unresolvedGroups;

    @JsonProperty("effective")
    private final String effective;

    public RoleMembershipView(boolean direct, List<String> viaGroups, List<String> unresolvedGroups, String effective) {
        this.direct = direct;
        this.viaGroups = viaGroups == null ? Collections.<String>emptyList() : Collections.unmodifiableList(viaGroups);
        this.unresolvedGroups = unresolvedGroups == null
                ? Collections.<String>emptyList() : Collections.unmodifiableList(unresolvedGroups);
        this.effective = effective;
    }

    public boolean isDirect() {
        return direct;
    }

    public List<String> getViaGroups() {
        return viaGroups;
    }

    public List<String> getUnresolvedGroups() {
        return unresolvedGroups;
    }

    public String getEffective() {
        return effective;
    }
}
