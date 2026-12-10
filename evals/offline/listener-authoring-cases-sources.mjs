// Judge-only evidence frozen across arms. Jira and HAPI declarations below are
// selected javap excerpts from the actual target libraries, not runtime tests.
// Documentary excerpts are from the pinned Adaptavist Data Center snapshot.
const jira = (type, excerpt) => `Jira DC 10.3.24 / jira-api-10.3.24.jar / ${type} (javap -public)\n${excerpt}`;
const hapi = (type, excerpt) => `ScriptRunner DC 9.47.0 / scriptrunner-9.47.0.jar / ${type} (javap -public)\n${excerpt}`;
const delegate = excerpt => hapi('com.adaptavist.hapi.jira.issues.delegate.AbstractIssuesDelegate (superclass of IssueUpdateDelegate)', excerpt);
const docs = (path, excerpt) => `Adaptavist ScriptRunner for Jira Data Center documentation\nhttps://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/${path}.md\n${excerpt}`;

const common = [
  docs('features/listeners/custom-listener',
    'The `event` object will be passed to the script in the binding. For issue related events, this will be an [`IssueEvent`](https://docs.atlassian.com/software/jira/docs/api/latest/com/atlassian/jira/event/issue/IssueEvent.html) .'),
  jira('com.atlassian.jira.event.issue.IssueEvent', `public com.atlassian.jira.issue.Issue getIssue();
public com.atlassian.jira.user.ApplicationUser getUser();
public java.lang.Long getEventTypeId();`),
  jira('com.atlassian.jira.event.type.EventType', `public static final java.lang.Long ISSUE_CREATED_ID;
public static final java.lang.Long ISSUE_UPDATED_ID;
public static final java.lang.Long ISSUE_WORKLOGGED_ID;`),
  jira('com.atlassian.jira.issue.Issue', `public abstract java.lang.Long getId();
public abstract java.lang.String getKey();
public abstract com.atlassian.jira.project.Project getProjectObject();
public abstract java.lang.Long getProjectId();
public abstract com.atlassian.jira.issue.issuetype.IssueType getIssueType();
public abstract com.atlassian.jira.issue.issuetype.IssueType getIssueTypeObject();
public abstract com.atlassian.jira.user.ApplicationUser getAssignee();
public abstract java.lang.String getResolutionId();
public abstract java.lang.String getStatusId();`),
  jira('com.atlassian.jira.project.Project', 'public abstract java.lang.String getKey();'),
  jira('com.atlassian.jira.issue.IssueConstant (superinterface of IssueType and Priority)', `public abstract java.lang.String getId();
public abstract java.lang.String getName();`),
  jira('com.atlassian.jira.component.ComponentAccessor', 'public static <T> T getComponent(java.lang.Class<T>);'),
];

const write = [
  docs('hapi/update-issues', `def issue = Issues.getByKey('ABC-1')

issue.update {
	setSummary('an updated summary')
	setDescription('hello *world*')
}`),
  jira('com.atlassian.jira.component.ComponentAccessor', 'public static com.atlassian.jira.issue.IssueManager getIssueManager();'),
  jira('com.atlassian.jira.issue.IssueManager', `public abstract com.atlassian.jira.issue.MutableIssue getIssueObject(java.lang.Long) throws com.atlassian.jira.exception.DataAccessException;
public abstract com.atlassian.jira.issue.MutableIssue getIssueObject(java.lang.String) throws com.atlassian.jira.exception.DataAccessException;
public abstract com.atlassian.jira.issue.Issue updateIssue(com.atlassian.jira.user.ApplicationUser, com.atlassian.jira.issue.MutableIssue, com.atlassian.jira.event.type.EventDispatchOption, boolean);`),
  jira('com.atlassian.jira.event.type.EventDispatchOption', `public static final com.atlassian.jira.event.type.EventDispatchOption DO_NOT_DISPATCH;
public static final com.atlassian.jira.event.type.EventDispatchOption ISSUE_UPDATED;`),
  hapi('com.adaptavist.hapi.jira.issues.delegate.IssueUpdateDelegate', `public void setEventDispatchOption(com.atlassian.jira.event.type.EventDispatchOption);
public void setSendEmail(boolean);`),
];

const groups = {
  change: [
    jira('com.atlassian.jira.event.issue.IssueEvent', 'public org.ofbiz.core.entity.GenericValue getChangeLog();'),
    jira('com.atlassian.jira.component.ComponentAccessor', 'public static com.atlassian.jira.issue.changehistory.ChangeHistoryManager getChangeHistoryManager();'),
    jira('com.atlassian.jira.issue.changehistory.ChangeHistoryManager', 'public abstract com.atlassian.jira.issue.changehistory.ChangeHistory getChangeHistoryById(java.lang.Long);'),
    jira('com.atlassian.jira.issue.changehistory.ChangeHistory', 'public java.util.List<com.atlassian.jira.issue.history.ChangeItemBean> getChangeItemBeans();'),
    jira('com.atlassian.jira.issue.history.ChangeItemBean', `public java.lang.String getField();
public java.lang.String getFrom();
public java.lang.String getFromString();
public java.lang.String getTo();
public java.lang.String getToString();`),
    `Atlassian OFBiz entityengine 4.0.2 / entityengine-4.0.2.jar (javap -public)
org.ofbiz.core.entity.GenericValue:
public java.util.List<org.ofbiz.core.entity.GenericValue> getRelated(java.lang.String) throws org.ofbiz.core.entity.GenericEntityException;
org.ofbiz.core.entity.GenericEntity (superclass of GenericValue):
public java.lang.String getString(java.lang.String);
public java.lang.Long getLong(java.lang.String);`,
    `Jira DC 10.3.24 / WEB-INF/classes/entitydefs/entitymodel.xml / ChangeGroup → ChildChangeItem relation
<relation type="many" title="Child" rel-entity-name="ChangeItem">
            <key-map field-name="id" rel-field-name="group"/>
        </relation>`,
    `Jira DC 10.3.24 / WEB-INF/classes/entitydefs/entitymodel.xml / ChangeItem fields
<field name="field" type="long-varchar"/>
<field name="oldvalue" type="extremely-long"/>
<field name="oldstring" type="extremely-long"/>
<field name="newvalue" type="extremely-long"/>
<field name="newstring" type="extremely-long"/>`,
  ],
  dueDate: [
    ...write,
    jira('com.atlassian.jira.issue.Issue', `public abstract java.sql.Timestamp getDueDate();
public abstract boolean isSubTask();
public abstract com.atlassian.jira.issue.Issue getParentObject();`),
    jira('com.atlassian.jira.issue.MutableIssue', 'public abstract void setDueDate(java.sql.Timestamp);'),
    delegate(`public void setDueDate(java.lang.String);
public void setDueDate(groovy.lang.Closure<?>);`),
    hapi('com.adaptavist.hapi.jira.fields.dates.DateUpdater', `public void set(java.sql.Timestamp);
public void set(java.time.LocalDate);`),
    hapi('com.adaptavist.hapi.jira.fields.dates.AbstractDateUpdater (superclass of DateUpdater)', 'public void clear();'),
    docs('hapi/update-fields', `// additionally you can use a Timestamp, e.g. for copying from another issue
    setDueDate {
        set(otherIssue.dueDate)
    }
    // or use a LocalDate object, for instance to set the date to 7 days from now
    setDueDate {
        set(LocalDate.now().plusDays(7))
    }`),
  ],
  labels: [
    ...write,
    jira('com.atlassian.jira.issue.Issue', 'public abstract java.util.Set<com.atlassian.jira.issue.label.Label> getLabels();'),
    jira('com.atlassian.jira.issue.label.Label', 'public java.lang.String getLabel();'),
    jira('com.atlassian.jira.issue.label.LabelManager', `public abstract java.util.Set<com.atlassian.jira.issue.label.Label> getLabels(java.lang.Long);
public abstract java.util.Set<com.atlassian.jira.issue.label.Label> setLabels(com.atlassian.jira.user.ApplicationUser, java.lang.Long, java.util.Set<java.lang.String>, boolean, boolean);
public abstract com.atlassian.jira.issue.label.Label addLabel(com.atlassian.jira.user.ApplicationUser, java.lang.Long, java.lang.String, boolean);`),
    delegate(`public void setLabels(java.lang.String...);
public void setLabels(groovy.lang.Closure<?>);`),
    hapi('com.adaptavist.hapi.jira.fields.util.AbstractMultiByStringIdUpdater (superclass of LabelsUpdater)', `public void add(java.lang.String...);
public boolean remove(java.lang.String...);`),
  ],
  users: [
    hapi('com.adaptavist.hapi.jira.users.Users', 'public static com.atlassian.jira.user.ApplicationUser getByName(java.lang.String);'),
    jira('com.atlassian.jira.component.ComponentAccessor', 'public static com.atlassian.jira.user.util.UserManager getUserManager();'),
    jira('com.atlassian.jira.user.util.UserManager', 'public abstract com.atlassian.jira.user.ApplicationUser getUserByName(java.lang.String);'),
  ],
  vote: [
    jira('com.atlassian.jira.component.ComponentAccessor', 'public static com.atlassian.jira.issue.vote.VoteManager getVoteManager();'),
    jira('com.atlassian.jira.issue.vote.VoteManager', `public abstract boolean addVote(com.atlassian.jira.user.ApplicationUser, com.atlassian.jira.issue.Issue);
public abstract boolean hasVoted(com.atlassian.jira.user.ApplicationUser, com.atlassian.jira.issue.Issue);`),
    jira('com.atlassian.jira.issue.Issue', 'public abstract com.atlassian.jira.issue.priority.Priority getPriority();'),
  ],
  watchers: [
    jira('com.atlassian.jira.component.ComponentAccessor', 'public static com.atlassian.jira.issue.watchers.WatcherManager getWatcherManager();'),
    jira('com.atlassian.jira.issue.watchers.WatcherManager', `public abstract boolean isWatching(com.atlassian.jira.user.ApplicationUser, com.atlassian.jira.issue.Issue);
public abstract com.atlassian.jira.issue.Issue stopWatching(com.atlassian.jira.user.ApplicationUser, com.atlassian.jira.issue.Issue);`),
  ],
  links: [
    ...write,
    hapi('com.adaptavist.hapi.jira.issues.Issues', 'public static com.atlassian.jira.issue.Issue getByKey(java.lang.String);'),
    jira('com.atlassian.jira.component.ComponentAccessor', 'public static com.atlassian.jira.issue.link.IssueLinkManager getIssueLinkManager();'),
    jira('com.atlassian.jira.issue.link.IssueLinkManager', `public abstract void createIssueLink(java.lang.Long, java.lang.Long, java.lang.Long, java.lang.Long, com.atlassian.jira.user.ApplicationUser) throws com.atlassian.jira.exception.CreateException;
public abstract java.util.List<com.atlassian.jira.issue.link.IssueLink> getOutwardLinks(java.lang.Long);`),
    jira('com.atlassian.jira.issue.link.IssueLinkTypeManager', 'public abstract java.util.Collection<com.atlassian.jira.issue.link.IssueLinkType> getIssueLinkTypesByOutwardDescription(java.lang.String);'),
    jira('com.atlassian.jira.issue.link.IssueLinkType', `public abstract java.lang.Long getId();
public abstract java.lang.String getOutward();`),
    jira('com.atlassian.jira.issue.link.IssueLink', `public abstract java.lang.Long getDestinationId();
public abstract com.atlassian.jira.issue.link.IssueLinkType getIssueLinkType();`),
    delegate(`public void setLinks(java.lang.String, java.lang.String...);
public void setLinks(java.lang.String, com.atlassian.jira.issue.Issue...);`),
    docs('hapi/work-with-issue-links', "source.link('blocks', destination)"),
    docs('hapi/work-with-issue-links', "issue.allOutwardLinks*.issueLinkType.outward == ['blocks']"),
  ],
  description: [
    ...write,
    jira('com.atlassian.jira.issue.Issue', `public abstract java.lang.String getDescription();
public abstract java.lang.String getEnvironment();`),
    jira('com.atlassian.jira.issue.MutableIssue', `public abstract void setDescription(java.lang.String);
public abstract void setEnvironment(java.lang.String);`),
    delegate(`public void setDescription(java.lang.String);
public void setEnvironment(java.lang.String);`),
  ],
  comments: [
    jira('com.atlassian.jira.component.ComponentAccessor', 'public static com.atlassian.jira.issue.comments.CommentManager getCommentManager();'),
    jira('com.atlassian.jira.issue.comments.CommentManager', 'public abstract com.atlassian.jira.issue.comments.Comment create(com.atlassian.jira.issue.Issue, com.atlassian.jira.user.ApplicationUser, java.lang.String, boolean);'),
    hapi('com.adaptavist.hapi.jira.issues.delegate.IssueUpdateDelegate', `public void setComment(java.lang.String, groovy.lang.Closure<?>);
public void setComment(java.lang.String);`),
    docs('hapi/work-with-comments', "Issues.getByKey('SR-1').addComment('This is a comment')"),
  ],
  versions: [
    ...write,
    jira('com.atlassian.jira.issue.Issue', 'public abstract java.util.Collection<com.atlassian.jira.project.version.Version> getFixVersions();'),
    jira('com.atlassian.jira.issue.MutableIssue', 'public abstract void setFixVersions(java.util.Collection<com.atlassian.jira.project.version.Version>);'),
    jira('com.atlassian.jira.component.ComponentAccessor', 'public static com.atlassian.jira.project.version.VersionManager getVersionManager();'),
    jira('com.atlassian.jira.project.version.VersionManager', 'public abstract com.atlassian.jira.project.version.Version getVersion(java.lang.Long, java.lang.String);'),
    delegate(`public void setFixVersions(java.lang.String...);
public void setFixVersions(groovy.lang.Closure<?>);
public void setFixVersions(com.atlassian.jira.project.version.Version...);`),
    docs('hapi/update-fields', `setFixVersions {
		add('v2.0')
	}`),
  ],
  components: [
    ...write,
    jira('com.atlassian.jira.issue.Issue', 'public abstract java.util.Collection<com.atlassian.jira.bc.project.component.ProjectComponent> getComponents();'),
    jira('com.atlassian.jira.issue.MutableIssue', 'public abstract void setComponent(java.util.Collection<com.atlassian.jira.bc.project.component.ProjectComponent>);'),
    jira('com.atlassian.jira.component.ComponentAccessor', 'public static com.atlassian.jira.bc.project.component.ProjectComponentManager getProjectComponentManager();'),
    jira('com.atlassian.jira.bc.project.component.ProjectComponentManager', 'public abstract com.atlassian.jira.bc.project.component.ProjectComponent findByComponentName(java.lang.Long, java.lang.String);'),
    jira('com.atlassian.jira.bc.project.component.ProjectComponent', `public abstract java.lang.Long getId();
public abstract java.lang.String getName();`),
    delegate(`public void setComponents(java.lang.String...);
public void setComponents(com.atlassian.jira.bc.project.component.ProjectComponent...);
public void setComponents(groovy.lang.Closure<?>);`),
  ],
  priority: [
    ...write,
    jira('com.atlassian.jira.issue.Issue', 'public abstract com.atlassian.jira.issue.priority.Priority getPriority();'),
    jira('com.atlassian.jira.issue.MutableIssue', `public abstract void setPriority(com.atlassian.jira.issue.priority.Priority);
public abstract void setPriorityId(java.lang.String);`),
    delegate(`public void setPriority(java.lang.String);
public void setPriority(com.atlassian.jira.issue.priority.Priority);`),
  ],
  estimate: [
    ...write,
    jira('com.atlassian.jira.event.issue.IssueEvent', 'public com.atlassian.jira.issue.worklog.Worklog getWorklog();'),
    jira('com.atlassian.jira.issue.worklog.Worklog', 'public abstract java.lang.Long getTimeSpent();'),
    jira('com.atlassian.jira.issue.Issue', `public abstract java.lang.Long getOriginalEstimate();
public abstract java.lang.Long getEstimate();`),
    jira('com.atlassian.jira.issue.MutableIssue', `public abstract void setOriginalEstimate(java.lang.Long);
public abstract void setEstimate(java.lang.Long);`),
    delegate(`public void setOriginalEstimate(java.lang.Long);
public void setOriginalEstimate(java.lang.String);
public void setRemainingEstimate(java.lang.Long);
public void setRemainingEstimate(java.lang.String);
public void setOriginalAndRemainingEstimate(java.lang.Long, java.lang.Long);`),
  ],
  attachments: [
    jira('com.atlassian.jira.issue.Issue', 'public abstract java.util.Collection<com.atlassian.jira.issue.attachment.Attachment> getAttachments();'),
    jira('com.atlassian.jira.issue.attachment.Attachment', `public java.lang.Long getId();
public java.lang.String getFilename();`),
    `Jira DC 10.3.24 / WEB-INF/classes / com.atlassian.jira.issue.managers.DefaultAttachmentManager attachment-add change item (verified in javap -p -c)
The ChangeItemBean constructor receives field type "jira", field "Attachment", null old value and display value, attachment ID converted to String as the new value and Attachment.getFilename() as the new display value.`,
  ],
  assign: [
    ...write,
    jira('com.atlassian.jira.component.ComponentAccessor', 'public static com.atlassian.jira.bc.issue.IssueService getIssueService();'),
    jira('com.atlassian.jira.bc.issue.IssueService', `public abstract com.atlassian.jira.bc.issue.IssueService$AssignValidationResult validateAssign(com.atlassian.jira.user.ApplicationUser, java.lang.Long, java.lang.String);
public abstract com.atlassian.jira.bc.issue.IssueService$IssueResult assign(com.atlassian.jira.user.ApplicationUser, com.atlassian.jira.bc.issue.IssueService$AssignValidationResult);`),
    delegate(`public void setAssignee(java.lang.String);
public void setAssignee(com.atlassian.jira.user.ApplicationUser);`),
  ],
};

export function evidence(...names) {
  return Object.freeze([...new Set([...common, ...names.flatMap(name => groups[name])])]);
}
