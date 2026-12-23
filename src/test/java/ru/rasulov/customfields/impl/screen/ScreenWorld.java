package ru.rasulov.customfields.impl.screen;

import com.atlassian.beehive.ClusterLock;
import com.atlassian.jira.issue.CustomFieldManager;
import com.atlassian.jira.issue.fields.CustomField;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.issue.fields.OrderableField;
import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenLayoutItem;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenTab;
import com.atlassian.jira.permission.GlobalPermissionKey;
import com.atlassian.jira.security.GlobalPermissionManager;
import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.user.ApplicationUser;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.ActionPlanStore;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.InMemoryActionPlans;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.customfields.api.dto.screen.AddToScreensRequest;
import ru.rasulov.customfields.api.dto.screen.AddToScreensResponse;
import ru.rasulov.customfields.api.dto.screen.ScreenResult;
import ru.rasulov.customfields.api.dto.screen.ScreenTarget;
import ru.rasulov.customfields.impl.FieldJournalTestSupport;
import ru.rasulov.customfields.impl.JiraMocks;
import ru.rasulov.customfields.impl.context.ContextSummarizer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The real {@link FieldScreenServiceImpl} and {@link ScreenWriter} over Jira doubles: one custom field, one custom anchor
 * field, system fields, a lock that is free, the real preview store and journal. Screens are native-like doubles whose
 * tabs insert, remove and resequence the way Jira's do, so the written layout can be read back.
 */
final class ScreenWorld {
    static final String FIELD = "customfield_10500";
    static final String ANCHOR = "customfield_10501";

    final CustomFieldManager customFieldManager = mock(CustomFieldManager.class);
    final FieldManager fieldManager = mock(FieldManager.class);
    final JiraAuthenticationContext authenticationContext = mock(JiraAuthenticationContext.class);
    final GlobalPermissionManager permissions = mock(GlobalPermissionManager.class);
    final ApplicationUser admin = mock(ApplicationUser.class);
    final ClusterLock lock = mock(ClusterLock.class);
    final FieldScreenManager screenManager = mock(FieldScreenManager.class);
    final ActionPlanStore plans = InMemoryActionPlans.create();
    final ActionPlanCodec codec = new ActionPlanCodec();
    final FieldScreenServiceImpl service;
    final ru.rasulov.common.impl.undo.ChangeJournal journal;

    ScreenWorld() throws Exception {
        when(admin.getKey()).thenReturn("admin");
        when(admin.isActive()).thenReturn(true);
        when(authenticationContext.getLoggedInUser()).thenReturn(admin);
        when(permissions.hasPermission(GlobalPermissionKey.ADMINISTER, admin)).thenReturn(true);
        when(lock.tryLock(NamedLock.WAIT_SECONDS, TimeUnit.SECONDS)).thenReturn(true);
        customField(FIELD, "One");
        customField(ANCHOR, "Anchor");
        for (String id : new String[] {"summary", "description", "labels"}) systemField(id);
        journal = FieldJournalTestSupport.journal("admin");
        service = new FieldScreenServiceImpl(customFieldManager, fieldManager,
                new AdministratorGuard(authenticationContext, permissions,
                        ru.rasulov.common.impl.TestControlSettings.disabled()),
                new NamedLock(JiraMocks.lockService(lock)), mock(ScreenPlanner.class), new ScreenWriter(screenManager),
                new ContextSummarizer(), new PreviewPlanExecutor(plans, codec), codec,
                journal);
    }

    void close() {
        JiraMocks.closeJournals();
    }

    private void customField(String id, String name) {
        CustomField custom = mock(CustomField.class);
        when(custom.getId()).thenReturn(id);
        when(custom.getName()).thenReturn(name);
        when(customFieldManager.getCustomFieldObject(id)).thenReturn(custom);
    }

    private void systemField(String id) {
        OrderableField system = mock(OrderableField.class);
        when(system.getId()).thenReturn(id);
        when(system.getName()).thenReturn(id);
        when(fieldManager.isOrderableField(id)).thenReturn(true);
        when(fieldManager.getOrderableField(id)).thenReturn(system);
    }

    /** A system field Jira cannot put on a screen. */
    void notOrderable(String id) {
        when(fieldManager.isOrderableField(id)).thenReturn(false);
    }

    NativeTab tab(long id, String name, String... fields) {
        return new NativeTab(id, name, fields);
    }

    /** Registers a screen made of the tabs, in the order given. */
    FieldScreen screen(long id, String name, NativeTab... tabs) {
        FieldScreen screen = mock(FieldScreen.class);
        when(screen.getId()).thenReturn(id);
        when(screen.getName()).thenReturn(name);
        List<FieldScreenTab> nativeTabs = new ArrayList<>();
        for (int i = 0; i < tabs.length; i++) {
            nativeTabs.add(tabs[i].tab);
            when(tabs[i].tab.getPosition()).thenReturn(i);
        }
        when(screen.getTabs()).thenReturn(nativeTabs);
        when(screen.containsField(anyString())).thenAnswer(call ->
                Arrays.stream(tabs).anyMatch(each -> each.fieldIds().contains(call.getArgument(0))));
        when(screenManager.getFieldScreen(id)).thenReturn(screen);
        return screen;
    }

    /** The fields of every tab of the screen, in order: {@code {tabName: [fieldId, ...]}}. */
    Map<String, List<String>> layout(long screenId) {
        Map<String, List<String>> layout = new LinkedHashMap<>();
        for (FieldScreenTab tab : screenManager.getFieldScreen(screenId).getTabs()) {
            List<String> fields = new ArrayList<>();
            for (FieldScreenLayoutItem item : tab.getFieldScreenLayoutItems()) fields.add(item.getFieldId());
            layout.put(tab.getName(), fields);
        }
        return layout;
    }

    AddToScreensResponse apply(AddToScreensResponse preview) {
        if (preview.getPlanId() == null) throw new AssertionError("a writable preview must issue a plan");
        return service.addToScreens(new AddToScreensRequest(null, false, null, preview.getPlanId()));
    }

    static List<ScreenTarget> targets(long... ids) {
        List<ScreenTarget> targets = new ArrayList<>();
        for (long id : ids) targets.add(new ScreenTarget(id, null, null, null));
        return targets;
    }

    static List<String> ids(String... ids) {
        return Arrays.asList(ids);
    }

    static ScreenResult only(AddToScreensResponse response) {
        return response.getFields().get(0).getResults().get(0);
    }

    static List<ScreenResult> results(AddToScreensResponse response) {
        return response.getFields().get(0).getResults();
    }

    /**
     * A tab that stores its items like Jira's: an indexed add resequences only the tail, a remove resequences all.
     * The hooks run around the real change and may throw to stand for a Jira failure before it or after it was saved.
     */
    static final class NativeTab {
        final FieldScreenTab tab = mock(FieldScreenTab.class);
        final List<FieldScreenLayoutItem> items = new ArrayList<>();
        final long id;
        private long nextItemId;
        Consumer<NativeTab> beforeRemove = t -> { };
        Consumer<NativeTab> afterRemove = t -> { };
        Consumer<NativeTab> beforeAdd = t -> { };
        Consumer<NativeTab> afterAdd = t -> { };
        int removes;
        int adds;

        private NativeTab(long id, String name, String... fields) {
            this.id = id;
            when(tab.getId()).thenReturn(id);
            when(tab.getName()).thenReturn(name);
            when(tab.getFieldScreenLayoutItems()).thenAnswer(call -> new ArrayList<>(items));
            when(tab.getFieldScreenLayoutItem(anyInt())).thenAnswer(call -> items.get((Integer) call.getArgument(0)));
            doAnswer(call -> {
                java.util.Map<Integer, FieldScreenLayoutItem> order = call.getArgument(0);
                items.removeAll(order.values());
                for (java.util.Map.Entry<Integer, FieldScreenLayoutItem> entry : order.entrySet()) {
                    items.add(entry.getKey(), entry.getValue());
                }
                resequence(0);
                return null;
            }).when(tab).moveFieldScreenLayoutItemToPosition(org.mockito.ArgumentMatchers.anyMap());
            doAnswer(call -> {
                adds++;
                beforeAdd.accept(this);
                insert(call.getArgument(0), call.getArgument(1));
                afterAdd.accept(this);
                return null;
            }).when(tab).addFieldScreenLayoutItem(anyString(), anyInt());
            doAnswer(call -> {
                removes++;
                beforeRemove.accept(this);
                items.remove((int) (Integer) call.getArgument(0));
                resequence(0);
                afterRemove.accept(this);
                return null;
            }).when(tab).removeFieldScreenLayoutItem(anyInt());
            for (String field : fields) insert(field, items.size());
        }

        void insert(String field, int index) {
            FieldScreenLayoutItem item = mock(FieldScreenLayoutItem.class);
            when(item.getId()).thenReturn(id * 1000 + nextItemId++);
            when(item.getFieldId()).thenReturn(field);
            items.add(index, item);
            resequence(index);
        }

        void resequence(int from) {
            for (int i = from; i < items.size(); i++) when(items.get(i).getPosition()).thenReturn(i);
        }

        /** Raw position of the item at {@code index}, to leave gaps as persisted screens have. */
        void setPosition(int index, int position) {
            when(items.get(index).getPosition()).thenReturn(position);
        }

        List<String> fieldIds() {
            List<String> fields = new ArrayList<>();
            for (FieldScreenLayoutItem item : items) fields.add(item.getFieldId());
            return fields;
        }
    }
}
