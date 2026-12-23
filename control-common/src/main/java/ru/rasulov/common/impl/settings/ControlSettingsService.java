package ru.rasulov.common.impl.settings;

import com.atlassian.crowd.embedded.api.Group;
import com.atlassian.jira.avatar.Avatar;
import com.atlassian.jira.avatar.AvatarService;
import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.permission.GlobalPermissionKey;
import com.atlassian.jira.security.GlobalPermissionManager;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.atlassian.sal.api.pluginsettings.PluginSettingsFactory;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.api.exception.InvalidRequestException;

import javax.inject.Inject;
import javax.inject.Named;
import java.io.IOException;
import java.io.StringWriter;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Storage, validation, and candidate lookup for Control administrator whitelist settings.
 */
@Named
public class ControlSettingsService {
    public static final String STORAGE_KEY = "ru.rasulov.control.adminWhitelist";
    public static final String COMMENT_REQUIRED_SCREEN_KEY = "ru.rasulov.control.commentRequiredScreen";
    public static final int SEARCH_LIMIT = 20;
    private static final int SCHEMA_VERSION = 1;

    private static final JsonFactory JSON_FACTORY = new JsonFactory()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private static final Comparator<ApplicationUser> CANDIDATE_ORDER = Comparator
            .comparing((ApplicationUser u) -> safeString(u.getName()), String.CASE_INSENSITIVE_ORDER)
            .thenComparing(u -> safeString(u.getName()))
            .thenComparing(u -> safeString(u.getKey()));

    private final PluginSettingsFactory settingsFactory;
    private final GlobalPermissionManager globalPermissionManager;
    private final GroupManager groupManager;
    private final UserManager userManager;
    private final AvatarService avatarService;
    private final FieldScreenManager fieldScreenManager;

    public enum ScreenSettingStatus {
        ABSENT,
        VALID,
        CORRUPTED,
        UNAVAILABLE
    }

    public static final class CommentScreenSnapshot {
        private final ScreenSettingStatus status;
        private final Long screenId;
        private final String rawValue;

        public CommentScreenSnapshot(ScreenSettingStatus status, Long screenId, String rawValue) {
            this.status = Objects.requireNonNull(status, "status");
            this.screenId = screenId;
            this.rawValue = rawValue;
        }

        public ScreenSettingStatus status() {
            return status;
        }

        public Long screenId() {
            return screenId;
        }

        public String rawValue() {
            return rawValue;
        }
    }

    public static final class ScreenOption {
        private final long id;
        private final String name;

        public ScreenOption(long id, String name) {
            this.id = id;
            this.name = safeString(name);
        }

        public long id() {
            return id;
        }

        public String name() {
            return name;
        }
    }

    public enum CommentScreenPageStatus {
        ABSENT,
        VALID,
        MISSING,
        CORRUPTED,
        UNAVAILABLE
    }

    public static final class CommentScreenPageState {
        private final CommentScreenPageStatus status;
        private final Long screenId;
        private final String screenName;
        private final String rawValue;

        public CommentScreenPageState(CommentScreenPageStatus status, Long screenId, String screenName, String rawValue) {
            this.status = Objects.requireNonNull(status, "status");
            this.screenId = screenId;
            this.screenName = screenName;
            this.rawValue = rawValue;
        }

        public CommentScreenPageStatus status() {
            return status;
        }

        public Long screenId() {
            return screenId;
        }

        public String screenName() {
            return screenName;
        }

        public String rawValue() {
            return rawValue;
        }
    }

    public enum PolicyStatus {
        ABSENT,
        VALID,
        CORRUPTED,
        UNAVAILABLE
    }

    public static final class PolicySnapshot {
        private final PolicyStatus status;
        private final boolean enabled;
        private final List<String> keys;
        private final Set<String> keySet;

        public PolicySnapshot(PolicyStatus status, boolean enabled, List<String> keys) {
            this.status = Objects.requireNonNull(status, "status");
            this.enabled = enabled;
            List<String> copy = keys == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(keys));
            this.keys = copy;
            this.keySet = copy.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(new LinkedHashSet<>(copy));
        }

        public PolicyStatus status() {
            return status;
        }

        public boolean enabled() {
            return enabled;
        }

        public List<String> keys() {
            return keys;
        }

        public boolean isAllowed(String userKey) {
            if (status == PolicyStatus.ABSENT) {
                return true;
            }
            if (status != PolicyStatus.VALID) {
                return false;
            }
            if (!enabled) {
                return true;
            }
            return userKey != null && !userKey.trim().isEmpty() && keySet.contains(userKey);
        }
    }

    public static final class AdminCandidate {
        private final String key;
        private final String username;
        private final String displayName;
        private final String avatarUrl;
        private final boolean valid;

        public AdminCandidate(String key, String username, String displayName, String avatarUrl, boolean valid) {
            this.key = key;
            this.username = username;
            this.displayName = displayName;
            this.avatarUrl = avatarUrl;
            this.valid = valid;
        }

        public String key() {
            return key;
        }

        public String username() {
            return username;
        }

        public String displayName() {
            return displayName;
        }

        public String avatarUrl() {
            return avatarUrl;
        }

        public boolean valid() {
            return valid;
        }
    }

    public static final class PageState {
        private final PolicyStatus status;
        private final boolean enabled;
        private final List<AdminCandidate> selected;

        public PageState(PolicyStatus status, boolean enabled, List<AdminCandidate> selected) {
            this.status = Objects.requireNonNull(status, "status");
            this.enabled = enabled;
            this.selected = selected == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(selected));
        }

        public PolicyStatus status() {
            return status;
        }

        public boolean enabled() {
            return enabled;
        }

        public List<AdminCandidate> selected() {
            return selected;
        }
    }

    public static final class StorageUnavailableException extends RuntimeException {
        public StorageUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class SettingsValidationException extends InvalidRequestException {
        private final String i18nSuffix;

        public SettingsValidationException(String i18nSuffix, String message) {
            super(message);
            this.i18nSuffix = Objects.requireNonNull(i18nSuffix, "i18nSuffix");
        }

        public String i18nSuffix() {
            return i18nSuffix;
        }
    }

    public ControlSettingsService(PluginSettingsFactory settingsFactory,
                                  GlobalPermissionManager globalPermissionManager,
                                  GroupManager groupManager,
                                  UserManager userManager,
                                  AvatarService avatarService) {
        this(settingsFactory, globalPermissionManager, groupManager, userManager, avatarService, null);
    }

    @Inject
    public ControlSettingsService(@ComponentImport PluginSettingsFactory settingsFactory,
                                  @ComponentImport GlobalPermissionManager globalPermissionManager,
                                  @ComponentImport GroupManager groupManager,
                                  @ComponentImport UserManager userManager,
                                  @ComponentImport AvatarService avatarService,
                                  @ComponentImport FieldScreenManager fieldScreenManager) {
        this.settingsFactory = Objects.requireNonNull(settingsFactory, "settingsFactory");
        this.globalPermissionManager = Objects.requireNonNull(globalPermissionManager, "globalPermissionManager");
        this.groupManager = Objects.requireNonNull(groupManager, "groupManager");
        this.userManager = Objects.requireNonNull(userManager, "userManager");
        this.avatarService = avatarService;
        this.fieldScreenManager = fieldScreenManager;
    }

    private static final Comparator<FieldScreen> SCREEN_ORDER = Comparator
            .comparing((FieldScreen s) -> safeString(s.getName()).toLowerCase(Locale.ROOT))
            .thenComparing(FieldScreen::getId, Comparator.nullsLast(Comparator.naturalOrder()));

    public CommentScreenSnapshot readCommentRequiredScreen() {
        Object raw;
        try {
            raw = settingsFactory.createGlobalSettings().get(COMMENT_REQUIRED_SCREEN_KEY);
        } catch (RuntimeException e) {
            return new CommentScreenSnapshot(ScreenSettingStatus.UNAVAILABLE, null, null);
        }
        if (raw == null) {
            return new CommentScreenSnapshot(ScreenSettingStatus.ABSENT, null, null);
        }
        if (!(raw instanceof String)) {
            return new CommentScreenSnapshot(ScreenSettingStatus.CORRUPTED, null, String.valueOf(raw));
        }
        String rawStr = (String) raw;
        Long id = parsePositiveScreenId(rawStr);
        if (id == null) {
            return new CommentScreenSnapshot(ScreenSettingStatus.CORRUPTED, null, rawStr);
        }
        return new CommentScreenSnapshot(ScreenSettingStatus.VALID, id, rawStr);
    }

    public CommentScreenPageState loadCommentScreenPageState() {
        CommentScreenSnapshot snap = readCommentRequiredScreen();
        if (snap.status() == ScreenSettingStatus.ABSENT) {
            return new CommentScreenPageState(CommentScreenPageStatus.ABSENT, null, null, null);
        }
        if (snap.status() == ScreenSettingStatus.CORRUPTED) {
            return new CommentScreenPageState(CommentScreenPageStatus.CORRUPTED, null, null, snap.rawValue());
        }
        if (snap.status() == ScreenSettingStatus.UNAVAILABLE) {
            return new CommentScreenPageState(CommentScreenPageStatus.UNAVAILABLE, null, null, null);
        }
        if (fieldScreenManager == null) {
            return new CommentScreenPageState(CommentScreenPageStatus.UNAVAILABLE, null, null, null);
        }
        FieldScreen screen;
        try {
            screen = fieldScreenManager.getFieldScreen(snap.screenId());
        } catch (RuntimeException e) {
            return new CommentScreenPageState(CommentScreenPageStatus.UNAVAILABLE, null, null, null);
        }
        if (screen == null) {
            return new CommentScreenPageState(CommentScreenPageStatus.MISSING, snap.screenId(), null, snap.rawValue());
        }
        return new CommentScreenPageState(
                CommentScreenPageStatus.VALID, screen.getId(), safeString(screen.getName()), snap.rawValue());
    }

    public List<ScreenOption> searchScreens(String query) {
        if (fieldScreenManager == null) {
            throw new StorageUnavailableException("FieldScreenManager is unavailable.", null);
        }
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        Collection<FieldScreen> all = fieldScreenManager.getFieldScreens();
        List<FieldScreen> matched = new ArrayList<>();
        if (all != null) {
            for (FieldScreen screen : all) {
                if (screen == null || screen.getId() == null) {
                    continue;
                }
                if (needle.isEmpty()
                        || String.valueOf(screen.getId()).contains(needle)
                        || safeString(screen.getName()).toLowerCase(Locale.ROOT).contains(needle)) {
                    matched.add(screen);
                }
            }
        }
        matched.sort(SCREEN_ORDER);
        int limit = Math.min(matched.size(), SEARCH_LIMIT);
        List<ScreenOption> result = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            FieldScreen screen = matched.get(i);
            result.add(new ScreenOption(screen.getId(), safeString(screen.getName())));
        }
        return Collections.unmodifiableList(result);
    }

    public CommentScreenSnapshot saveCommentRequiredScreen(ApplicationUser actor, String rawScreenId) {
        requireSystemAdministrator(actor);

        if (rawScreenId == null) {
            throw new SettingsValidationException("commentScreen.error.invalidId",
                    "Screen ID parameter is required.");
        }
        if (rawScreenId.isEmpty()) {
            try {
                settingsFactory.createGlobalSettings().remove(COMMENT_REQUIRED_SCREEN_KEY);
            } catch (RuntimeException e) {
                throw new StorageUnavailableException("Failed to clear comment_required screen setting.", e);
            }
            return new CommentScreenSnapshot(ScreenSettingStatus.ABSENT, null, null);
        }

        Long id = parsePositiveScreenId(rawScreenId);
        if (id == null) {
            throw new SettingsValidationException("commentScreen.error.invalidId",
                    "Screen ID must be a positive integer.");
        }
        if (fieldScreenManager == null) {
            throw new StorageUnavailableException("FieldScreenManager is unavailable.", null);
        }
        FieldScreen screen;
        try {
            screen = fieldScreenManager.getFieldScreen(id);
        } catch (RuntimeException e) {
            throw new StorageUnavailableException("Failed to verify screen in Jira.", e);
        }
        if (screen == null) {
            throw new SettingsValidationException("commentScreen.error.notFound",
                    "No Jira screen has ID " + id + ".");
        }

        String stored = Long.toString(id);
        try {
            settingsFactory.createGlobalSettings().put(COMMENT_REQUIRED_SCREEN_KEY, stored);
        } catch (RuntimeException e) {
            throw new StorageUnavailableException("Failed to write comment_required screen setting.", e);
        }
        return new CommentScreenSnapshot(ScreenSettingStatus.VALID, id, stored);
    }

    private static Long parsePositiveScreenId(String value) {
        if (value == null || value.isEmpty() || value.charAt(0) == '0') {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
        }
        try {
            long parsed = Long.parseLong(value);
            return parsed > 0L ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public PolicySnapshot readPolicy() {
        Object raw;
        try {
            raw = settingsFactory.createGlobalSettings().get(STORAGE_KEY);
        } catch (RuntimeException e) {
            return new PolicySnapshot(PolicyStatus.UNAVAILABLE, false, Collections.emptyList());
        }
        if (raw == null) {
            return new PolicySnapshot(PolicyStatus.ABSENT, false, Collections.emptyList());
        }
        if (!(raw instanceof String)) {
            return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
        }
        return parseJsonV1((String) raw);
    }

    public PageState loadPageState(ApplicationUser viewer) {
        PolicySnapshot policy = readPolicy();
        if (policy.status() != PolicyStatus.VALID) {
            return new PageState(policy.status(), false, Collections.emptyList());
        }
        List<AdminCandidate> selected = new ArrayList<>(policy.keys().size());
        for (String key : policy.keys()) {
            ApplicationUser user = userManager.getUserByKey(key);
            if (user == null) {
                selected.add(new AdminCandidate(key, "", "", "", false));
            } else {
                boolean valid = isActiveAdmin(user);
                selected.add(new AdminCandidate(
                        key,
                        safeString(user.getName()),
                        safeString(user.getDisplayName()),
                        resolveAvatarUrl(viewer, user),
                        valid));
            }
        }
        return new PageState(PolicyStatus.VALID, policy.enabled(), selected);
    }

    public List<AdminCandidate> searchAdmins(ApplicationUser viewer, String query) {
        Set<String> groupNames = new LinkedHashSet<>();
        collectGroupNames(groupNames, globalPermissionManager.getGroupsWithPermission(GlobalPermissionKey.ADMINISTER));
        collectGroupNames(groupNames, globalPermissionManager.getGroupsWithPermission(GlobalPermissionKey.SYSTEM_ADMIN));

        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        Map<String, ApplicationUser> matchedByKey = new LinkedHashMap<>();

        for (String groupName : groupNames) {
            Collection<ApplicationUser> users = groupManager.getUsersInGroup(groupName, Boolean.FALSE);
            if (users == null) {
                continue;
            }
            for (ApplicationUser user : users) {
                if (user == null) {
                    continue;
                }
                String key = user.getKey();
                if (key == null || key.trim().isEmpty() || matchedByKey.containsKey(key)) {
                    continue;
                }
                if (!isActiveAdmin(user)) {
                    continue;
                }
                if (!matchesQuery(user, needle)) {
                    continue;
                }
                matchedByKey.put(key, user);
            }
        }

        List<ApplicationUser> sorted = new ArrayList<>(matchedByKey.values());
        sorted.sort(CANDIDATE_ORDER);

        int limit = Math.min(sorted.size(), SEARCH_LIMIT);
        List<AdminCandidate> result = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            ApplicationUser user = sorted.get(i);
            result.add(new AdminCandidate(
                    user.getKey(),
                    safeString(user.getName()),
                    safeString(user.getDisplayName()),
                    resolveAvatarUrl(viewer, user),
                    true));
        }
        return Collections.unmodifiableList(result);
    }

    public PolicySnapshot save(ApplicationUser actor, boolean enabled, List<String> requestedKeys) {
        requireSystemAdministrator(actor);

        PolicySnapshot current = readPolicy();
        if (current.status() == PolicyStatus.UNAVAILABLE) {
            throw new StorageUnavailableException("Control settings storage is unavailable.", null);
        }

        Set<String> uniqueKeys = new LinkedHashSet<>();
        if (requestedKeys != null) {
            for (String key : requestedKeys) {
                if (key == null || key.trim().isEmpty()) {
                    if (enabled) {
                        throw new SettingsValidationException("error.invalidUser",
                                "Whitelist contains an empty user key.");
                    }
                    continue;
                }
                uniqueKeys.add(key);
            }
        }

        List<String> validKeys = new ArrayList<>(uniqueKeys.size());
        for (String key : uniqueKeys) {
            ApplicationUser user = userManager.getUserByKey(key);
            boolean valid = user != null && isActiveAdmin(user);
            if (valid) {
                validKeys.add(key);
            } else if (enabled) {
                throw new SettingsValidationException("error.invalidUser",
                        "User is unknown, inactive, or not a Jira administrator: " + key);
            }
        }

        if (enabled) {
            if (validKeys.isEmpty()) {
                throw new SettingsValidationException("error.emptyKeys",
                        "Whitelist must contain at least one active Jira administrator when enabled.");
            }
            String actorKey = actor.getKey();
            if (actorKey == null || !validKeys.contains(actorKey)) {
                throw new SettingsValidationException("error.selfRequired",
                        "You must include yourself in the whitelist when enabling it.");
            }
        }

        String json = serializeJsonV1(enabled, validKeys);
        try {
            settingsFactory.createGlobalSettings().put(STORAGE_KEY, json);
        } catch (RuntimeException e) {
            throw new StorageUnavailableException("Failed to write Control settings to storage.", e);
        }
        return new PolicySnapshot(PolicyStatus.VALID, enabled, validKeys);
    }

    private void requireSystemAdministrator(ApplicationUser actor) {
        if (actor == null) {
            throw new AccessException("Authentication is required.", true);
        }
        if (!actor.isActive()
                || !globalPermissionManager.hasPermission(GlobalPermissionKey.ADMINISTER, actor)
                || !globalPermissionManager.hasPermission(GlobalPermissionKey.SYSTEM_ADMIN, actor)) {
            throw new AccessException("Jira system administrator permission is required.", false);
        }
    }

    private boolean isActiveAdmin(ApplicationUser user) {
        return user.isActive() && globalPermissionManager.hasPermission(GlobalPermissionKey.ADMINISTER, user);
    }

    private static void collectGroupNames(Set<String> target, Collection<Group> groups) {
        if (groups == null) {
            return;
        }
        for (Group group : groups) {
            if (group != null && group.getName() != null && !group.getName().isEmpty()) {
                target.add(group.getName());
            }
        }
    }

    private static boolean matchesQuery(ApplicationUser user, String needle) {
        if (needle.isEmpty()) {
            return true;
        }
        String displayName = safeString(user.getDisplayName()).toLowerCase(Locale.ROOT);
        String username = safeString(user.getName()).toLowerCase(Locale.ROOT);
        return displayName.contains(needle) || username.contains(needle);
    }

    private String resolveAvatarUrl(ApplicationUser viewer, ApplicationUser target) {
        if (avatarService == null || target == null) {
            return "";
        }
        try {
            URI uri = avatarService.getAvatarURL(viewer, target, Avatar.Size.SMALL);
            return uri == null ? "" : uri.toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static PolicySnapshot parseJsonV1(String raw) {
        if (raw.trim().isEmpty()) {
            return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
        }
        try (JsonParser parser = JSON_FACTORY.createParser(raw)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
            }

            boolean seenV = false;
            boolean seenEnabled = false;
            boolean seenKeys = false;
            boolean enabled = false;
            List<String> keys = new ArrayList<>();

            JsonToken token;
            while ((token = parser.nextToken()) != JsonToken.END_OBJECT) {
                if (token != JsonToken.FIELD_NAME) {
                    return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
                }
                String fieldName = parser.getCurrentName();
                JsonToken valueToken = parser.nextToken();
                if ("v".equals(fieldName)) {
                    if (seenV || valueToken != JsonToken.VALUE_NUMBER_INT
                            || parser.getNumberType() != JsonParser.NumberType.INT
                            || parser.getIntValue() != SCHEMA_VERSION) {
                        return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
                    }
                    seenV = true;
                } else if ("enabled".equals(fieldName)) {
                    if (seenEnabled || (valueToken != JsonToken.VALUE_TRUE && valueToken != JsonToken.VALUE_FALSE)) {
                        return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
                    }
                    enabled = (valueToken == JsonToken.VALUE_TRUE);
                    seenEnabled = true;
                } else if ("keys".equals(fieldName)) {
                    if (seenKeys || valueToken != JsonToken.START_ARRAY) {
                        return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
                    }
                    JsonToken elemToken;
                    while ((elemToken = parser.nextToken()) != JsonToken.END_ARRAY) {
                        if (elemToken != JsonToken.VALUE_STRING) {
                            return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
                        }
                        String key = parser.getText();
                        if (key == null || key.trim().isEmpty()) {
                            return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
                        }
                        keys.add(key);
                    }
                    seenKeys = true;
                } else {
                    return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
                }
            }

            if (parser.nextToken() != null || !seenV || !seenEnabled || !seenKeys) {
                return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
            }
            if (enabled && keys.isEmpty()) {
                return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
            }
            return new PolicySnapshot(PolicyStatus.VALID, enabled, keys);
        } catch (IOException e) {
            return new PolicySnapshot(PolicyStatus.CORRUPTED, false, Collections.emptyList());
        }
    }

    private static String serializeJsonV1(boolean enabled, List<String> keys) {
        StringWriter writer = new StringWriter();
        try (JsonGenerator gen = JSON_FACTORY.createGenerator(writer)) {
            gen.writeStartObject();
            gen.writeNumberField("v", SCHEMA_VERSION);
            gen.writeBooleanField("enabled", enabled);
            gen.writeArrayFieldStart("keys");
            for (String key : keys) {
                gen.writeString(key);
            }
            gen.writeEndArray();
            gen.writeEndObject();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize Control settings JSON.", e);
        }
        return writer.toString();
    }

    private static String safeString(String value) {
        return value == null ? "" : value;
    }
}
