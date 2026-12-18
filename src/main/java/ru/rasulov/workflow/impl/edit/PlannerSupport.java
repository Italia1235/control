package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.issue.status.Status;
import com.atlassian.jira.security.roles.ProjectRole;
import ru.rasulov.workflow.impl.StatusCatalog;
import java.util.List;
import java.util.UUID;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationPlan.map;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationPlan.ConfigurationFailure;

/** Request checks and dependency fact mappers shared by the configure_workflow planners. */
final class PlannerSupport {
    private PlannerSupport() {}
    /** Jira reads a status created without a description back as null while the request is normalized to ""; both sides compare as trimmed text. */
    static String normalizedDescription(String description){return description==null?"":description.trim();}
    static Object statusFacts(Status status){return status==null?null:map("id",status.getId(),"name",status.getName(),"description",normalizedDescription(status.getDescription()),"category",StatusCatalog.categoryOf(status));}
    static Object roleFacts(ProjectRole role){return map("id",role.getId(),"name",role.getName(),"description",role.getDescription());}
    static String functionId(int id,String rule){return UUID.nameUUIDFromBytes(("configure_workflow:"+id+":"+rule).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();}
    static String key(String key,String label){nonblank(key,label);return key;}
    static String nonblank(String value,String label){if(value==null || value.isBlank())fail("VALIDATION_ERROR",label+" must be nonblank.");return value.trim();}
    static <T> List<T> list(List<T> values){return values==null?List.of():values;}
    static void limit(List<?> list,int max,String label){if(list.size()>max)fail("VALIDATION_ERROR",label+" exceeds "+max+".");}
    static void xmlText(String text){if(text!=null)for(int i=0;i<text.length();){int c=text.codePointAt(i);if(!(c==9 || c==10 || c==13 || (c>=32 && c<=0xD7FF) || (c>=0xE000 && c<=0xFFFD) || (c>=0x10000 && c<=0x10FFFF)))fail("VALIDATION_ERROR","Text contains a character not representable in XML.");i+=Character.charCount(c);}}
    static void fail(String code,String message){throw new ConfigurationFailure(code,message);}
}
