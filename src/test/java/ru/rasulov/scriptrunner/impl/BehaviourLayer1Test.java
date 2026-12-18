package ru.rasulov.scriptrunner.impl;

import org.junit.Test;
import ru.rasulov.common.api.exception.ServiceException;
import ru.rasulov.common.impl.undo.UndoStep;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.BehaviourEditState;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.FieldState;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.IssueType;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.RoleCondition;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.ScriptConfiguration;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.ServerValidationField;
import ru.rasulov.scriptrunner.impl.BehaviourFormTest.FakeFormField;
import ru.rasulov.scriptrunner.impl.BehaviourFormTest.FormRuntime;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Configuration;
import ru.rasulov.scriptrunner.impl.BehaviourSource.FieldScript;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Inventory;
import ru.rasulov.scriptrunner.impl.BehaviourSource.ProjectPair;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteOutcome;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteRequest;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteSession;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteStatus;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.ActionBranch;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.DecodeResult;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.Form;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.ManagedSpec;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.Rule;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.RuleCondition;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;
import static org.mockito.Mockito.verifyNoInteractions;
import static ru.rasulov.scriptrunner.impl.BehaviourConfigurationFixture.*;
import static ru.rasulov.scriptrunner.impl.BehaviourFixture.PRIVATE_MARKER;

/**
 * Layer 1 unit tests for BehaviourSource write/verify/rollback, BehaviourTemplateCodec generation/verification/Groovy
 * execution, and BehaviourUndoHandler conflict detection and compensation.
 */
public class BehaviourLayer1Test {

    @Test
    public void writeShapeRejectsMissingWriteMethodsOnEmptyCatalogAndAcceptsOtherCompatibleVersion() throws Exception {
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            BehaviourSource source = new BehaviourSource(sr.plugins);

            sr.missingWriteMethod = true;
            try {
                source.readForWrite();
                fail("Expected write-shape rejection on empty catalog");
            } catch (ServiceException expected) {
                assertFalse(expected.getMessage().contains(PRIVATE_MARKER));
            }
            sr.missingWriteMethod = false;

            sr.version = "9.47.0";
            Inventory inv = source.readForWrite();
            assertEquals("9.47.0", inv.version());
            assertFalse(inv.verifiedFormat());
            assertEquals(1, sr.configReads);
            assertEquals(1, sr.mappingReads);
            assertEquals(0, sr.pointReads);
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void sourceCreateUpdateDeleteConfirmAndScaleWithoutPointReads() throws Exception {
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            for (int i = 1; i <= 105; i++) {
                String id = String.format("ext-%03d", i);
                sr.add(BehaviourFixture.behaviour(id, BehaviourFixture.field("summary")))
                        .project(30L, null, new IssueType((long) i, id));
            }
            BehaviourSource source = new BehaviourSource(sr.plugins);

            // Preview bulk read: 1 config read, 1 mapping read, 0 point reads
            sr.configReads = 0;
            sr.mappingReads = 0;
            sr.pointReads = 0;
            Inventory previewInv = source.readForWrite();
            assertEquals(105, previewInv.configurations().size());
            assertEquals(1, sr.configReads);
            assertEquals(1, sr.mappingReads);
            assertEquals(0, sr.pointReads);

            // Create: 1 prepare read + 1 post-write verify read = 2 bulk reads, 0 point reads
            sr.configReads = 0;
            sr.mappingReads = 0;
            sr.pointReads = 0;
            ManagedSpec v1 = ndaSpec(List.of(new ProjectPair("10", "1")), "12 months");
            WriteSession createSession = source.openWrite();
            createSession.read();
            WriteOutcome created = createSession.create(BehaviourTemplateCodec.render("NDA Rule", v1));
            assertEquals(WriteStatus.CONFIRMED, created.status());
            assertNotNull(created.behaviourId());
            assertNotNull(created.persisted());
            assertEquals(2, sr.configReads);
            assertEquals(2, sr.mappingReads);
            assertEquals(0, sr.pointReads);
            assertEquals(106, sr.configurations.size());

            // Update mappings (add 10:2, keep 10:1) and rule default: 2 bulk reads, 0 point reads
            sr.configReads = 0;
            sr.mappingReads = 0;
            sr.pointReads = 0;
            ManagedSpec v2 = ndaSpec(List.of(new ProjectPair("10", "1"), new ProjectPair("10", "2")), "24 months");
            WriteSession updateSession = source.openWrite();
            updateSession.read();
            WriteOutcome updated = updateSession.update(created.behaviourId(), BehaviourTemplateCodec.render("NDA Rule", v2));
            assertEquals(WriteStatus.CONFIRMED, updated.status());
            assertEquals(2, updated.persisted().mappings().size());
            assertEquals(2, sr.configReads);
            assertEquals(2, sr.mappingReads);
            assertEquals(0, sr.pointReads);

            // Delete: confirmed removal, 105 unrelated behaviours untouched
            WriteSession deleteSession = source.openWrite();
            deleteSession.read();
            WriteOutcome deleted = deleteSession.delete(created.behaviourId());
            assertEquals(WriteStatus.CONFIRMED, deleted.status());
            assertEquals(105, sr.configurations.size());
            assertFalse(sr.configurations.containsKey(created.behaviourId()));
            assertEquals(0, sr.pointReads);
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void sourceRollsBackCleanlyWhenSrDisabledMidWriteWithoutReloadingPluginAndReportsPartialOnRecoveryFailure() throws Exception {
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            BehaviourSource source = new BehaviourSource(sr.plugins);
            ManagedSpec v1 = ndaSpec(List.of(new ProjectPair("10", "1")), "12 months");
            String emptyStore = sr.storeSnapshot();

            // 1. Disabled before write -> zero writes
            WriteSession preDisabled = source.openWrite();
            preDisabled.read();
            sr.enabled = false;
            try {
                preDisabled.create(BehaviourTemplateCodec.render("Pre Disable", v1));
                fail("Expected ServiceException when SR disabled before write");
            } catch (ServiceException expected) {
                assertFalse(expected.getMessage().contains(PRIVATE_MARKER));
            }
            assertEquals(0, sr.writeCount);
            assertEquals(emptyStore, sr.storeSnapshot());
            sr.enabled = true;

            // 2. Disabled mid-write on CREATE -> ROLLED_BACK + exact emptyStore restored even while sr.enabled == false
            WriteSession midCreate = source.openWrite();
            midCreate.read();
            sr.disableAfterConfigWrite = true;
            WriteOutcome failedCreate = midCreate.create(BehaviourTemplateCodec.render("Mid Create", v1));
            assertEquals(WriteStatus.ROLLED_BACK, failedCreate.status());
            assertFalse("SR stays disabled during rollback", sr.enabled);
            assertFalse(failedCreate.message().contains(PRIVATE_MARKER));
            assertEquals(emptyStore, sr.storeSnapshot());
            sr.enabled = true;

            // 3. Disabled mid-write on UPDATE (mapping add fails) -> ROLLED_BACK + exact beforeUpdateStore + foreign untouched
            sr.add(BehaviourFixture.behaviour("foreign-1", BehaviourFixture.field("summary")))
                    .project(20L, null, new IssueType(3L, "foreign-1"));
            WriteSession setup = source.openWrite();
            setup.read();
            String managedId = setup.create(BehaviourTemplateCodec.render("Managed", v1)).behaviourId();
            String beforeUpdateStore = sr.storeSnapshot();

            ManagedSpec v2 = ndaSpec(List.of(new ProjectPair("10", "1"), new ProjectPair("10", "2")), "36 months");
            WriteSession midUpdate = source.openWrite();
            midUpdate.read();
            sr.disableAfterConfigWrite = true;
            WriteOutcome failedUpdate = midUpdate.update(managedId, BehaviourTemplateCodec.render("Managed", v2));
            assertEquals(WriteStatus.ROLLED_BACK, failedUpdate.status());
            assertFalse(failedUpdate.message().contains(PRIVATE_MARKER));
            assertEquals(beforeUpdateStore, sr.storeSnapshot());
            sr.enabled = true;

            // 4. Disabled mid-write on UPDATE with NO mapping change (only rule text changed) -> still caught & rolled back
            ManagedSpec v2SameMapping = ndaSpec(List.of(new ProjectPair("10", "1")), "48 months");
            WriteSession midUpdateNoMap = source.openWrite();
            midUpdateNoMap.read();
            sr.disableAfterConfigWrite = true;
            WriteOutcome failedUpdateNoMap = midUpdateNoMap.update(managedId,
                    BehaviourTemplateCodec.render("Managed", v2SameMapping));
            assertEquals(WriteStatus.ROLLED_BACK, failedUpdateNoMap.status());
            assertEquals(beforeUpdateStore, sr.storeSnapshot());
            sr.enabled = true;

            // 5. Recovery failure -> PARTIAL (never falsely ROLLED_BACK or CONFIRMED) and no PRIVATE_MARKER leak
            WriteSession failRec = source.openWrite();
            failRec.read();
            sr.disableAfterConfigWrite = true;
            sr.failRecovery = true;
            WriteOutcome partial = failRec.create(BehaviourTemplateCodec.render("Fail Recovery", v1));
            assertEquals(WriteStatus.PARTIAL, partial.status());
            assertFalse(partial.message().contains(PRIVATE_MARKER));
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void codecRoundTripsDeterministicallyRejectsTamperingAndValidatesInvariants() throws Exception {
        ManagedSpec ordered = ndaSpec(List.of(new ProjectPair("10", "1"), new ProjectPair("10", "2")), "12 months");
        ManagedSpec reversed = ndaSpec(List.of(new ProjectPair("10", "2"), new ProjectPair("10", "1")), "12 months");
        WriteRequest r1 = BehaviourTemplateCodec.render("NDA", ordered);
        WriteRequest r2 = BehaviourTemplateCodec.render("NDA", reversed);
        assertEquals(r1.initialiserScript(), r2.initialiserScript());
        assertEquals(r1.fieldScripts(), r2.fieldScripts());

        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            BehaviourSource source = new BehaviourSource(sr.plugins);
            WriteSession session = source.openWrite();
            session.read();
            WriteOutcome created = session.create(r1);
            assertEquals(WriteStatus.CONFIRMED, created.status());

            DecodeResult ok = BehaviourTemplateCodec.verifyAndDecode(created.persisted());
            assertTrue("Expected Managed decode", ok instanceof DecodeResult.Managed);
            assertEquals(ordered, ((DecodeResult.Managed) ok).spec());

            // 1. Fake marker comment
            sr.add(new BehaviourEditState("fake", "Fake", false,
                    new ServerValidationField(new ScriptConfiguration(
                            "// CONTROL-MANAGED v1\nprintln '" + PRIVATE_MARKER + "'", null, false)),
                    List.of(BehaviourFixture.field(CF_NDA_TERM))))
                    .project(10L, null, new IssueType(1L, "fake"));

            // 2. FILE script
            sr.add(new BehaviourEditState("file", "File", false,
                    new ServerValidationField(new ScriptConfiguration(null, "scripts/a.groovy", false)),
                    List.of())).project(10L, null, new IssueType(1L, "file"));

            // 3. Secure / UNKNOWN script
            sr.add(new BehaviourEditState("sec", "Sec", false,
                    new ServerValidationField(new ScriptConfiguration("secret " + PRIVATE_MARKER, null, true)),
                    List.of())).project(10L, null, new IssueType(1L, "sec"));

            // 4. Tampered initialiser (+ "\n// edited")
            BehaviourEditState tamperedInit = sr.configurations.get(created.behaviourId());
            String originalInit = tamperedInit.getInit().getValidatorScript().getScript();
            tamperedInit.getInit().getValidatorScript().setScript(originalInit + "\n// edited");

            Inventory inv = source.read();
            for (String id : List.of("fake", "file", "sec", created.behaviourId())) {
                Configuration cfg = inv.configurations().stream().filter(c -> id.equals(c.id())).findFirst().orElseThrow();
                DecodeResult res = BehaviourTemplateCodec.verifyAndDecode(cfg);
                assertTrue("Expected Unmanaged for " + id, res instanceof DecodeResult.Unmanaged);
                assertFalse(((DecodeResult.Unmanaged) res).reason().contains(PRIVATE_MARKER));
            }

            // Restore init, tamper controlling field script
            tamperedInit.getInit().getValidatorScript().setScript(originalInit);
            FieldState controlField = tamperedInit.getFields().get(0);
            String originalFieldScript = controlField.getValidatorScript().getScript();
            controlField.getValidatorScript().setScript(originalFieldScript + "\n// tweaked");
            Configuration withTamperedField = findConfig(source.read(), created.behaviourId());
            assertTrue(BehaviourTemplateCodec.verifyAndDecode(withTamperedField) instanceof DecodeResult.Unmanaged);

            // Restore field script, add extra RoleCondition -> Unmanaged
            controlField.getValidatorScript().setScript(originalFieldScript);
            controlField.setWhen(List.of(new RoleCondition(10001L)));
            assertTrue(BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), created.behaviourId()))
                    instanceof DecodeResult.Unmanaged);
            controlField.setWhen(List.of());

            // Disabled -> Unmanaged
            tamperedInit.setDisabled(true);
            assertTrue(BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), created.behaviourId()))
                    instanceof DecodeResult.Unmanaged);
            tamperedInit.setDisabled(false);

            // Out-of-band extra mapping -> Unmanaged
            sr.project(30L, null, new IssueType(9L, created.behaviourId()));
            assertTrue(BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), created.behaviourId()))
                    instanceof DecodeResult.Unmanaged);
        } finally {
            BehaviourFixture.setScoped(null);
        }

        // Validation invariants
        // STATUS on CREATE rejected
        expectThrows(IllegalArgumentException.class, () -> new Rule(
                Form.CREATE, CF_AMOUNT, List.of(RuleCondition.status("200")),
                new ActionBranch(null, null, true, false, null),
                new ActionBranch(null, null, false, false, null)));
        // Mismatched keys between then & otherwise rejected
        expectThrows(IllegalArgumentException.class, () -> new Rule(
                Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                new ActionBranch(true, true, null, false, null),
                new ActionBranch(false, null, null, false, null)));
        // Hidden + required rejected
        expectThrows(IllegalArgumentException.class, () -> new ActionBranch(false, true, null, false, null));
        // Duplicate property writer on same (form, target) rejected
        expectThrows(IllegalArgumentException.class, () -> new ManagedSpec(1,
                List.of(new ProjectPair("10", "1")),
                List.of(
                        new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                                new ActionBranch(true, null, null, false, null),
                                new ActionBranch(false, null, null, false, null)),
                        new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_TRIGGER_2, "YES")),
                                new ActionBranch(true, null, null, false, null),
                                new ActionBranch(false, null, null, false, null)))));
        // Cascade default into controlling field on same form rejected
        expectThrows(IllegalArgumentException.class, () -> new ManagedSpec(1,
                List.of(new ProjectPair("10", "1")),
                List.of(
                        new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                                new ActionBranch(true, null, null, false, null),
                                new ActionBranch(false, null, null, false, null)),
                        new Rule(Form.CREATE, CF_CONTRACT_TYPE, List.of(RuleCondition.field(CF_TRIGGER_2, "YES")),
                                new ActionBranch(null, null, null, true, "2001"),
                                new ActionBranch(null, null, null, true, null)))));
    }

    @Test
    public void generatedGroovyExecutesCreateAndEditRulesAccurately() {
        // AC-8 style CREATE rules
        String trickyLiteral = "Auto: ${1+1} $x 'quoted'\nline2";
        ManagedSpec createSpec = new ManagedSpec(1, List.of(new ProjectPair("10", "1")), List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(true, true, null, true, "12 months"),
                        new ActionBranch(false, false, null, true, null)),
                new Rule(Form.CREATE, "summary", List.of(RuleCondition.field(CF_TRIGGER_2, "YES")),
                        new ActionBranch(null, null, false, true, trickyLiteral),
                        new ActionBranch(null, null, true, true, null))
        ));
        WriteRequest renderedCreate = BehaviourTemplateCodec.render("Create Lifecycle", createSpec);
        String createInit = renderedCreate.initialiserScript();
        String contractTypeScript = renderedCreate.fieldScripts().stream()
                .filter(f -> CF_CONTRACT_TYPE.equals(f.fieldId())).findFirst().orElseThrow().script();
        String trigger2Script = renderedCreate.fieldScripts().stream()
                .filter(f -> CF_TRIGGER_2.equals(f.fieldId())).findFirst().orElseThrow().script();

        try (FormRuntime runtime = new FormRuntime(10L, "1", null, null)) {
            FakeFormField contractType = runtime.addField(CF_CONTRACT_TYPE, "");
            FakeFormField ndaTerm = runtime.addField(CF_NDA_TERM, "");
            FakeFormField trigger2 = runtime.addField(CF_TRIGGER_2, "");
            FakeFormField summary = runtime.addField("summary", "");

            runtime.run(createInit, null);
            assertTrue(ndaTerm.isHidden());
            assertFalse(ndaTerm.isRequired());
            assertEquals("", ndaTerm.getFormValue());

            contractType.setFormValue("2001");
            runtime.run(contractTypeScript, CF_CONTRACT_TYPE);
            assertFalse(ndaTerm.isHidden());
            assertTrue(ndaTerm.isRequired());
            assertEquals("12 months", ndaTerm.getFormValue());

            ndaTerm.setFormValue("36 months");
            contractType.setFormValue("2002");
            runtime.run(contractTypeScript, CF_CONTRACT_TYPE);
            assertTrue(ndaTerm.isHidden());
            assertFalse(ndaTerm.isRequired());
            assertEquals("36 months", ndaTerm.getFormValue());

            contractType.setFormValue("2001");
            runtime.run(contractTypeScript, CF_CONTRACT_TYPE);
            assertFalse(ndaTerm.isHidden());
            assertTrue(ndaTerm.isRequired());
            assertEquals("36 months", ndaTerm.getFormValue());

            ndaTerm.setFormValue("0");
            runtime.run(contractTypeScript, CF_CONTRACT_TYPE);
            assertEquals("0", ndaTerm.getFormValue());

            ndaTerm.setFormValue("false");
            runtime.run(contractTypeScript, CF_CONTRACT_TYPE);
            assertEquals("false", ndaTerm.getFormValue());

            trigger2.setFormValue("YES");
            runtime.run(trigger2Script, CF_TRIGGER_2);
            assertFalse(summary.isReadOnly());
            assertEquals(trickyLiteral, summary.getFormValue());

            summary.setFormValue("User edited");
            runtime.run(trigger2Script, CF_TRIGGER_2);
            assertEquals("User edited", summary.getFormValue());

            runtime.removeField(CF_CONTRACT_TYPE);
            ndaTerm.setHidden(false);
            ndaTerm.setRequired(true);
            runtime.run(createInit, null);
            assertFalse(ndaTerm.isHidden());
            assertTrue(ndaTerm.isRequired());

            verifyNoInteractions(runtime.issueManager);
        }

        // AC-9 style EDIT rules + isolation
        ManagedSpec editSpec = new ManagedSpec(1, List.of(new ProjectPair("10", "1")), List.of(
                new Rule(Form.EDIT, CF_AMOUNT, List.of(RuleCondition.status(STATUS_APPROVED)),
                        new ActionBranch(null, null, true, false, null),
                        new ActionBranch(null, null, false, false, null)),
                new Rule(Form.EDIT, "description", List.of(RuleCondition.role(ROLE_LEGAL)),
                        new ActionBranch(null, null, false, false, null),
                        new ActionBranch(null, null, true, false, null))
        ));
        WriteRequest renderedEdit = BehaviourTemplateCodec.render("Edit Matrix", editSpec);
        assertTrue(renderedEdit.fieldScripts().isEmpty());
        String editInit = renderedEdit.initialiserScript();

        try (FormRuntime r = new FormRuntime(10L, "1", STATUS_APPROVED, null)) {
            r.setUserRoles("alice", Set.of("10:" + ROLE_LEGAL));
            FakeFormField amount = r.addField(CF_AMOUNT, "50000");
            FakeFormField desc = r.addField("description", "Contract");
            r.run(editInit, null);
            assertTrue(amount.isReadOnly());
            assertFalse(desc.isReadOnly());
            verifyNoInteractions(r.issueManager);
        }

        try (FormRuntime r = new FormRuntime(10L, "1", STATUS_APPROVED, null)) {
            r.setUserRoles("bob", Set.of("20:" + ROLE_LEGAL, "10:" + ROLE_FINANCE));
            FakeFormField amount = r.addField(CF_AMOUNT, "50000");
            FakeFormField desc = r.addField("description", "Contract");
            r.run(editInit, null);
            assertTrue(amount.isReadOnly());
            assertTrue(desc.isReadOnly());
            verifyNoInteractions(r.issueManager);
        }

        try (FormRuntime r = new FormRuntime(10L, "1", STATUS_DRAFT, null)) {
            r.setUserRoles("bob", Set.of("10:" + ROLE_FINANCE));
            FakeFormField amount = r.addField(CF_AMOUNT, "50000");
            amount.setReadOnly(true);
            r.addField("description", "Contract");
            r.run(editInit, null);
            assertFalse(amount.isReadOnly());
        }

        // Isolation: other project, other issueType, Create, Transition
        for (Object[] c : new Object[][]{
                {20L, "1", STATUS_APPROVED, null},
                {10L, "2", STATUS_APPROVED, null},
                {10L, "1", null, null},
                {10L, "1", STATUS_APPROVED, "Approve"}
        }) {
            try (FormRuntime r = new FormRuntime((Long) c[0], (String) c[1], (String) c[2], (String) c[3])) {
                r.setUserRoles("bob", Set.of());
                FakeFormField amount = r.addField(CF_AMOUNT, "50000");
                FakeFormField desc = r.addField("description", "Contract");
                r.run(editInit, null);
                assertFalse(amount.isReadOnly());
                assertFalse(desc.isReadOnly());
                verifyNoInteractions(r.issueManager);
            }
        }
    }

    @Test
    public void undoHandlerVerifiesPostStateCompensatesCreateAndUpdateAndRejectsExternalEdits() throws Exception {
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            sr.add(BehaviourFixture.behaviour("foreign-1", BehaviourFixture.field("summary")))
                    .project(20L, null, new IssueType(3L, "foreign-1"));
            String storeWithOnlyForeign = sr.storeSnapshot();

            BehaviourSource source = new BehaviourSource(sr.plugins);
            BehaviourUndoHandler handler = new BehaviourUndoHandler(sr.plugins);
            assertEquals(BehaviourUndoHandler.KIND, handler.kind());
            assertEquals(List.of(BehaviourConfigurationTools.LOCK_NAME), handler.lockNames(null));

            // Create v1
            ManagedSpec v1 = ndaSpec(List.of(new ProjectPair("10", "1")), "12 months");
            WriteSession s1 = source.openWrite();
            s1.read();
            WriteOutcome created = s1.create(BehaviourTemplateCodec.render("Managed Rule", v1));
            assertEquals(WriteStatus.CONFIRMED, created.status());
            String id = created.behaviourId();
            String storeV1 = sr.storeSnapshot();

            String absentJson = BehaviourUndoHandler.absentJson();
            String v1Json = BehaviourUndoHandler.stateJson(id, "Managed Rule", v1);
            assertFalse("Journal JSON must not contain raw Groovy code", v1Json.contains("getFieldById"));
            assertFalse("Journal JSON must not contain raw Groovy code", v1Json.contains("__ctx"));

            UndoStep createStep = new UndoStep(1L, BehaviourUndoHandler.KIND, "behaviour:" + id,
                    absentJson, v1Json, "APPLIED");
            assertEquals(Map.of("behaviourId", id, "behaviourName", "Managed Rule"), handler.publicIdentity(createStep));
            assertNull(handler.conflict(createStep));

            // Update v1 -> v2
            ManagedSpec v2 = ndaSpec(List.of(new ProjectPair("10", "1"), new ProjectPair("10", "2")), "24 months");
            WriteSession s2 = source.openWrite();
            s2.read();
            WriteOutcome updated = s2.update(id, BehaviourTemplateCodec.render("Managed Rule", v2));
            assertEquals(WriteStatus.CONFIRMED, updated.status());
            String v2Json = BehaviourUndoHandler.stateJson(id, "Managed Rule", v2);
            UndoStep updateStep = new UndoStep(2L, BehaviourUndoHandler.KIND, "behaviour:" + id,
                    v1Json, v2Json, "APPLIED");
            assertNull(handler.conflict(updateStep));

            // External name edit -> conflict detected & undo throws without modifying store
            sr.configurations.get(id).setName("Externally Edited Name");
            String nameConflict = handler.conflict(updateStep);
            assertNotNull(nameConflict);
            expectThrows(IllegalStateException.class, () -> handler.undo(updateStep, null));
            assertEquals("Externally Edited Name", sr.configurations.get(id).getName());

            // Restore name, test external script tamper -> conflict detected
            sr.configurations.get(id).setName("Managed Rule");
            String origInit = sr.configurations.get(id).getInit().getValidatorScript().getScript();
            sr.configurations.get(id).getInit().getValidatorScript().setScript(origInit + "\n// edited");
            assertNotNull(handler.conflict(updateStep));
            sr.configurations.get(id).getInit().getValidatorScript().setScript(origInit);

            // Disabled SR -> safe conflict
            sr.enabled = false;
            String disabledConflict = handler.conflict(updateStep);
            assertNotNull(disabledConflict);
            assertFalse(disabledConflict.contains(PRIVATE_MARKER));
            sr.enabled = true;

            // Undo update -> exact v1 restored, foreign-1 untouched
            assertNull(handler.conflict(updateStep));
            handler.undo(updateStep, null);
            assertEquals(storeV1, sr.storeSnapshot());
            // Idempotent re-undo of update
            assertNull(handler.conflict(updateStep));
            handler.undo(updateStep, null);
            assertEquals(storeV1, sr.storeSnapshot());

            // Undo create -> deleted, store matches only foreign-1
            assertNull(handler.conflict(createStep));
            handler.undo(createStep, null);
            assertEquals(storeWithOnlyForeign, sr.storeSnapshot());
            // Idempotent re-undo of create
            assertNull(handler.conflict(createStep));
            handler.undo(createStep, null);
            assertEquals(storeWithOnlyForeign, sr.storeSnapshot());

            // Uncertain step (null afterJson) -> conflict
            UndoStep uncertain = new UndoStep(3L, BehaviourUndoHandler.KIND, "behaviour:unknown",
                    absentJson, null, "PENDING");
            assertNotNull(handler.conflict(uncertain));
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void r8_fixtureCopiesParametersAndStoreSnapshotDetectsMetadataAndParameterDrift() throws Exception {
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            BehaviourSource source = new BehaviourSource(sr.plugins);
            ManagedSpec v1 = ndaSpec(List.of(new ProjectPair("10", "1")), "12 months");
            WriteSession createSession = source.openWrite();
            createSession.read();
            WriteOutcome created = createSession.create(BehaviourTemplateCodec.render("R8 Managed", v1));
            assertEquals(WriteStatus.CONFIRMED, created.status());

            // 1. Persisted Behaviour must have empty parameters (NOT default PRIVATE_MARKER)
            BehaviourEditState persisted = sr.configurations.get(created.behaviourId());
            assertNotNull(persisted);
            assertEquals("", persisted.getDescription());
            assertNull(persisted.getGuideWorkflow());
            assertNotNull(persisted.getInit().getValidatorScript().getParameters());
            assertTrue("Created initialiser script must persist empty parameters",
                    persisted.getInit().getValidatorScript().getParameters().isEmpty());
            assertNotNull(persisted.getFields().get(0).getValidatorScript().getParameters());
            assertTrue("Created field script must persist empty parameters",
                    persisted.getFields().get(0).getValidatorScript().getParameters().isEmpty());

            // 2. copyScript / copy must preserve non-empty, empty, and null parameters verbatim
            ScriptConfiguration withParams = new ScriptConfiguration();
            withParams.setScript("println 'hi'");
            withParams.setParameters(Map.of("env", "prod", "secret", PRIVATE_MARKER));
            ScriptConfiguration copiedWithParams = withParams.copyScript();
            assertEquals(Map.of("env", "prod", "secret", PRIVATE_MARKER), copiedWithParams.getParameters());

            ScriptConfiguration withEmpty = new ScriptConfiguration();
            withEmpty.setScript("println 'empty'");
            withEmpty.setParameters(Map.of());
            assertTrue(withEmpty.copyScript().getParameters().isEmpty());

            ScriptConfiguration withNull = new ScriptConfiguration();
            withNull.setScript("println 'null'");
            withNull.setParameters(null);
            assertNull(withNull.copyScript().getParameters());

            // 3. storeSnapshot must detect changes in description, guideWorkflow, init parameters, and field parameters
            String baseSnap = sr.storeSnapshot();

            persisted.setDescription("External description");
            assertFalse("storeSnapshot must include description", baseSnap.equals(sr.storeSnapshot()));
            persisted.setDescription("");
            assertEquals(baseSnap, sr.storeSnapshot());

            persisted.setGuideWorkflow("Classic Default Workflow");
            assertFalse("storeSnapshot must include guideWorkflow", baseSnap.equals(sr.storeSnapshot()));
            persisted.setGuideWorkflow(null);
            assertEquals(baseSnap, sr.storeSnapshot());

            persisted.getInit().getValidatorScript().setParameters(Map.of("k", PRIVATE_MARKER));
            assertFalse("storeSnapshot must include initialiser parameters", baseSnap.equals(sr.storeSnapshot()));
            persisted.getInit().getValidatorScript().setParameters(Map.of());
            assertEquals(baseSnap, sr.storeSnapshot());

            persisted.getFields().get(0).getValidatorScript().setParameters(Map.of("f", PRIVATE_MARKER));
            assertFalse("storeSnapshot must include field script parameters", baseSnap.equals(sr.storeSnapshot()));
            persisted.getFields().get(0).getValidatorScript().setParameters(Map.of());
            assertEquals(baseSnap, sr.storeSnapshot());

            // 4. Recovery after mid-write failure must restore description, guideWorkflow, and non-empty parameters
            persisted.setDescription("Preserved description");
            persisted.setGuideWorkflow("Preserved workflow");
            persisted.getInit().getValidatorScript().setParameters(Map.of("initKey", PRIVATE_MARKER, "mode", "strict"));
            persisted.getFields().get(0).getValidatorScript().setParameters(Map.of("fieldKey", PRIVATE_MARKER));
            String richBeforeSnap = sr.storeSnapshot();

            ManagedSpec v2 = ndaSpec(List.of(new ProjectPair("10", "1"), new ProjectPair("10", "2")), "24 months");
            WriteSession updateSession = source.openWrite();
            updateSession.read();
            sr.failAfterAddMappingCall = 1;
            WriteOutcome rolledBack = updateSession.update(created.behaviourId(),
                    BehaviourTemplateCodec.render("R8 Managed", v2));
            assertEquals(WriteStatus.ROLLED_BACK, rolledBack.status());
            assertFalse(rolledBack.message().contains(PRIVATE_MARKER));
            assertEquals("Full store snapshot including description/guideWorkflow/parameters must be restored",
                    richBeforeSnap, sr.storeSnapshot());
            BehaviourEditState restored = sr.configurations.get(created.behaviourId());
            assertEquals("Preserved description", restored.getDescription());
            assertEquals("Preserved workflow", restored.getGuideWorkflow());
            assertEquals(Map.of("initKey", PRIVATE_MARKER, "mode", "strict"),
                    restored.getInit().getValidatorScript().getParameters());
            assertEquals(Map.of("fieldKey", PRIVATE_MARKER),
                    restored.getFields().get(0).getValidatorScript().getParameters());
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void r4_verifyAndDecodeRejectsExternalDescriptionGuideWorkflowAndScriptParameters() throws Exception {
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            BehaviourSource source = new BehaviourSource(sr.plugins);
            ManagedSpec v1 = ndaSpec(List.of(new ProjectPair("10", "1")), "12 months");
            WriteSession session = source.openWrite();
            session.read();
            WriteOutcome created = session.create(BehaviourTemplateCodec.render("R4 Ownership", v1));
            assertEquals(WriteStatus.CONFIRMED, created.status());
            String id = created.behaviourId();
            BehaviourEditState raw = sr.configurations.get(id);

            assertTrue(BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), id)) instanceof DecodeResult.Managed);

            // 1. Non-empty description (including whitespace) -> Unmanaged
            raw.setDescription("External note");
            DecodeResult descRes = BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), id));
            assertTrue("External description must make Behaviour Unmanaged", descRes instanceof DecodeResult.Unmanaged);
            raw.setDescription(" ");
            assertTrue("Whitespace description must make Behaviour Unmanaged",
                    BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), id)) instanceof DecodeResult.Unmanaged);
            raw.setDescription("");
            assertTrue(BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), id)) instanceof DecodeResult.Managed);

            // 2. Non-empty guideWorkflow -> Unmanaged
            raw.setGuideWorkflow("Software Simplified Workflow");
            DecodeResult gwRes = BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), id));
            assertTrue("External guideWorkflow must make Behaviour Unmanaged", gwRes instanceof DecodeResult.Unmanaged);
            raw.setGuideWorkflow(null);
            assertTrue(BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), id)) instanceof DecodeResult.Managed);

            // 3. Initialiser script parameters -> Unmanaged without leaking parameter value
            raw.getInit().getValidatorScript().setParameters(Map.of("token", PRIVATE_MARKER));
            DecodeResult initParamRes = BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), id));
            assertTrue("Initialiser script parameters must make Behaviour Unmanaged",
                    initParamRes instanceof DecodeResult.Unmanaged);
            assertFalse(((DecodeResult.Unmanaged) initParamRes).reason().contains(PRIVATE_MARKER));
            raw.getInit().getValidatorScript().setParameters(Map.of());
            assertTrue(BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), id)) instanceof DecodeResult.Managed);

            // 4. Controlling field script parameters -> Unmanaged without leaking parameter value
            raw.getFields().get(0).getValidatorScript().setParameters(Map.of("apiKey", PRIVATE_MARKER));
            DecodeResult fieldParamRes = BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), id));
            assertTrue("Field script parameters must make Behaviour Unmanaged",
                    fieldParamRes instanceof DecodeResult.Unmanaged);
            assertFalse(((DecodeResult.Unmanaged) fieldParamRes).reason().contains(PRIVATE_MARKER));
            raw.getFields().get(0).getValidatorScript().setParameters(Map.of());
            assertTrue(BehaviourTemplateCodec.verifyAndDecode(findConfig(source.read(), id)) instanceof DecodeResult.Managed);
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void r5_actualStateCompensationRevertsMutatedMappingsIncludingBatchSecondAndNeverSkipsRecoveryOnVerifyFailure()
            throws Exception {
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            sr.add(BehaviourFixture.behaviour("foreign-1", BehaviourFixture.field("summary")))
                    .project(20L, null, new IssueType(3L, "foreign-1"));
            BehaviourSource source = new BehaviourSource(sr.plugins);

            // Create baseline managed behaviour with 2 initial mappings (10:1, 10:2)
            ManagedSpec v1 = ndaSpec(List.of(new ProjectPair("10", "1"), new ProjectPair("10", "2")), "12 months");
            WriteSession setup = source.openWrite();
            setup.read();
            WriteOutcome baseCreated = setup.create(BehaviourTemplateCodec.render("R5 Managed", v1));
            assertEquals(WriteStatus.CONFIRMED, baseCreated.status());
            String managedId = baseCreated.behaviourId();
            String beforeUpdateStore = sr.storeSnapshot();

            // Update swaps (10:1, 10:2) -> (10:3, 10:4): 2 adds + 2 removes
            ManagedSpec v2 = ndaSpec(List.of(new ProjectPair("10", "3"), new ProjectPair("10", "4")), "36 months");
            WriteRequest updateReq = BehaviourTemplateCodec.render("R5 Managed", v2);

            // 1. Update: addMapping mutates 1st pair (10:3) and throws before returning
            WriteSession s1 = source.openWrite();
            s1.read();
            sr.failAfterAddMappingCall = 1;
            WriteOutcome out1 = s1.update(managedId, updateReq);
            assertEquals(WriteStatus.ROLLED_BACK, out1.status());
            assertFalse(out1.message().contains(PRIVATE_MARKER));
            assertEquals("1st mutated addMapping must be rolled back", beforeUpdateStore, sr.storeSnapshot());

            // 2. Update: addMapping mutates 2nd pair in batch (10:4) and throws before returning
            WriteSession s2 = source.openWrite();
            s2.read();
            sr.failAfterAddMappingCall = 2;
            WriteOutcome out2 = s2.update(managedId, updateReq);
            assertEquals(WriteStatus.ROLLED_BACK, out2.status());
            assertFalse(out2.message().contains(PRIVATE_MARKER));
            assertEquals("2nd mutated addMapping in batch must be rolled back", beforeUpdateStore, sr.storeSnapshot());

            // 3. Update: both adds succeed, deleteProjectMapping mutates 1st removed pair (10:1) and throws
            WriteSession s3 = source.openWrite();
            s3.read();
            sr.failAfterDeleteMappingCall = 1;
            WriteOutcome out3 = s3.update(managedId, updateReq);
            assertEquals(WriteStatus.ROLLED_BACK, out3.status());
            assertFalse(out3.message().contains(PRIVATE_MARKER));
            assertEquals("1st mutated deleteProjectMapping must be restored", beforeUpdateStore, sr.storeSnapshot());

            // 4. Update: both adds succeed, deleteProjectMapping mutates 2nd removed pair (10:2) and throws
            WriteSession s4 = source.openWrite();
            s4.read();
            sr.failAfterDeleteMappingCall = 2;
            WriteOutcome out4 = s4.update(managedId, updateReq);
            assertEquals(WriteStatus.ROLLED_BACK, out4.status());
            assertFalse(out4.message().contains(PRIVATE_MARKER));
            assertEquals("2nd mutated deleteProjectMapping in batch must be restored",
                    beforeUpdateStore, sr.storeSnapshot());

            // 5. Create: createConfig persists new behaviour and throws before returning ID
            ManagedSpec createSpec = ndaSpec(List.of(new ProjectPair("10", "3"), new ProjectPair("10", "4")), "6 months");
            WriteRequest createReq = BehaviourTemplateCodec.render("R5 New", createSpec);
            // Ownership of a same-name object is not provable without the returned identifier -> UNKNOWN, kept.
            Set<String> idsBeforeOrphan = new java.util.HashSet<>(sr.configurations.keySet());
            WriteSession s5 = source.openWrite();
            s5.read();
            sr.failAfterCreateConfigOnce = true;
            int writesBeforeOrphan = sr.writeCount;
            WriteOutcome out5 = s5.create(createReq);
            assertEquals(WriteStatus.UNKNOWN, out5.status());
            assertFalse(out5.message().contains(PRIVATE_MARKER));
            assertEquals("Recovery must not write when ownership cannot be proven",
                    writesBeforeOrphan + 1, sr.writeCount);
            assertEquals("Exactly the unproven same-name object remains", 1,
                    sr.configurations.keySet().stream().filter(k -> !idsBeforeOrphan.contains(k)).count());
            sr.configurations.keySet().removeIf(k -> !idsBeforeOrphan.contains(k));
            assertEquals(beforeUpdateStore, sr.storeSnapshot());

            // 6. Create: addMapping mutates 2nd mapping in batch and throws
            WriteSession s6 = source.openWrite();
            s6.read();
            sr.failAfterAddMappingCall = 2;
            WriteOutcome out6 = s6.create(createReq);
            assertEquals(WriteStatus.ROLLED_BACK, out6.status());
            assertFalse(out6.message().contains(PRIVATE_MARKER));
            assertEquals("All mappings including 2nd in create batch must be deleted",
                    beforeUpdateStore, sr.storeSnapshot());

            // 7. Delete: deleteMappingsByBehaviourId mutates then throws -> restored
            WriteSession s7 = source.openWrite();
            s7.read();
            sr.failAfterDeleteMappingsByBehaviourOnce = true;
            WriteOutcome out7 = s7.delete(managedId);
            assertEquals(WriteStatus.ROLLED_BACK, out7.status());
            assertFalse(out7.message().contains(PRIVATE_MARKER));
            assertEquals("Mappings deleted before exception must be restored", beforeUpdateStore, sr.storeSnapshot());

            // 8. Delete: deleteConfig mutates then throws -> restored
            WriteSession s8 = source.openWrite();
            s8.read();
            sr.failAfterDeleteConfigOnce = true;
            WriteOutcome out8 = s8.delete(managedId);
            assertEquals(WriteStatus.ROLLED_BACK, out8.status());
            assertFalse(out8.message().contains(PRIVATE_MARKER));
            assertEquals("Config deleted before exception must be restored", beforeUpdateStore, sr.storeSnapshot());

            // 9. verifyCreate: transient read failure must trigger recovery and clean up -> ROLLED_BACK
            WriteSession s9 = source.openWrite();
            s9.read();
            sr.failMappingsOnce = true;
            WriteOutcome out9 = s9.create(createReq);
            assertEquals(WriteStatus.ROLLED_BACK, out9.status());
            assertFalse(out9.message().contains(PRIVATE_MARKER));
            assertEquals("Failed verifyCreate must roll back created behaviour", beforeUpdateStore, sr.storeSnapshot());

            // 11. verifyUpdate: transient read failure must trigger recovery -> ROLLED_BACK
            WriteSession s11 = source.openWrite();
            s11.read();
            sr.failMappingsOnce = true;
            WriteOutcome out11 = s11.update(managedId, updateReq);
            assertEquals(WriteStatus.ROLLED_BACK, out11.status());
            assertFalse(out11.message().contains(PRIVATE_MARKER));
            assertEquals("Failed verifyUpdate must restore prior behaviour state",
                    beforeUpdateStore, sr.storeSnapshot());

            // 13. delete post-verify read failure must attempt recovery -> ROLLED_BACK
            WriteSession s13 = source.openWrite();
            s13.read();
            sr.failMappingsOnce = true;
            WriteOutcome out13 = s13.delete(managedId);
            assertEquals(WriteStatus.ROLLED_BACK, out13.status());
            assertFalse(out13.message().contains(PRIVATE_MARKER));
            assertEquals("Failed delete verification must restore deleted behaviour",
                    beforeUpdateStore, sr.storeSnapshot());

            // 12. verifyUpdate: persistent read failure -> recovery cannot read, so it writes nothing (UNKNOWN).
            // The update itself performs exactly 5 writes: setConfig, 2 addMapping, 2 deleteProjectMapping.
            WriteSession s12 = source.openWrite();
            s12.read();
            sr.failMappings = true;
            int writesBeforeS12 = sr.writeCount;
            WriteOutcome out12 = s12.update(managedId, updateReq);
            sr.failMappings = false;
            assertEquals(WriteStatus.UNKNOWN, out12.status());
            assertFalse(out12.message().contains(PRIVATE_MARKER));
            assertEquals("Unreadable state: no compensating writes", writesBeforeS12 + 5, sr.writeCount);

            // 10. verifyCreate: persistent read failure -> recovery cannot read, so it writes nothing (UNKNOWN).
            // The create itself performs exactly 4 writes: createConfig, setConfig, 2 addMapping.
            WriteSession s10 = source.openWrite();
            s10.read();
            sr.failMappings = true;
            int writesBeforeS10 = sr.writeCount;
            WriteOutcome out10 = s10.create(createReq);
            sr.failMappings = false;
            assertEquals(WriteStatus.UNKNOWN, out10.status());
            assertFalse(out10.message().contains(PRIVATE_MARKER));
            assertEquals("Unreadable state: no compensating writes", writesBeforeS10 + 4, sr.writeCount);
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void r11_foreignSameNameObjectBeforeCreateConfigExceptionIsKeptAndReportedUnknown() throws Exception {
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            BehaviourSource source = new BehaviourSource(sr.plugins);
            WriteRequest createReq = BehaviourTemplateCodec.render("Shared Name",
                    ndaSpec(List.of(new ProjectPair("10", "1")), "6 months"));
            WriteSession session = source.openWrite();
            session.read();
            sr.failCreateConfigAfterForeignSameName = true;
            int writesBefore = sr.writeCount;
            WriteOutcome outcome = session.create(createReq);

            assertEquals(WriteStatus.UNKNOWN, outcome.status());
            assertFalse(outcome.message().contains(PRIVATE_MARKER));
            assertTrue("Message names the unproven object: " + outcome.message(),
                    outcome.message().contains("foreign-same-name"));
            assertNotNull("Foreign object must survive", sr.configurations.get("foreign-same-name"));
            assertEquals("Only the failed createConfig call wrote", writesBefore + 1, sr.writeCount);
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void r12_updateCompensationRevertsOnlyOwnChangesAndNeverOverwritesExternalOnes() throws Exception {
        // A. foreign binding + external description edit between the write and the exception -> nothing is touched
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            BehaviourSource source = new BehaviourSource(sr.plugins);
            WriteSession setup = source.openWrite();
            setup.read();
            WriteOutcome base = setup.create(BehaviourTemplateCodec.render("R12 Managed",
                    ndaSpec(List.of(new ProjectPair("10", "1"), new ProjectPair("10", "2")), "12 months")));
            assertEquals(WriteStatus.CONFIRMED, base.status());
            String id = base.behaviourId();
            WriteRequest updateReq = BehaviourTemplateCodec.render("R12 Managed",
                    ndaSpec(List.of(new ProjectPair("10", "3"), new ProjectPair("10", "4")), "36 months"));

            WriteSession s = source.openWrite();
            s.read();
            sr.failAfterAddMappingCall = 1;
            int[] writesAtFailure = new int[1];
            String[] storeAtFailure = new String[1];
            sr.beforeInjectedAddMappingFailure = () -> {
                sr.project(20L, null, new IssueType(5L, id));
                sr.configurations.get(id).setDescription("External description");
                writesAtFailure[0] = sr.writeCount;
                storeAtFailure[0] = sr.storeSnapshot();
            };
            WriteOutcome outcome = s.update(id, updateReq);
            sr.beforeInjectedAddMappingFailure = null;

            assertEquals(WriteStatus.UNKNOWN, outcome.status());
            assertFalse(outcome.message().contains(PRIVATE_MARKER));
            assertEquals("Recovery must not write over external changes", writesAtFailure[0], sr.writeCount);
            assertEquals("External description kept", "External description",
                    sr.configurations.get(id).getDescription());
            assertTrue("External binding kept", sr.storeSnapshot().contains("PROJECT:20:5=" + id));
            assertEquals("Store is exactly as the external actor left it", storeAtFailure[0], sr.storeSnapshot());
        } finally {
            BehaviourFixture.setScoped(null);
        }

        // B. foreign binding only -> own changes are reverted, the foreign binding stays
        BehaviourFixture sr2 = new BehaviourFixture();
        BehaviourFixture.setScoped(sr2);
        try {
            BehaviourSource source = new BehaviourSource(sr2.plugins);
            WriteSession setup = source.openWrite();
            setup.read();
            WriteOutcome base = setup.create(BehaviourTemplateCodec.render("R12 Managed B",
                    ndaSpec(List.of(new ProjectPair("10", "1"), new ProjectPair("10", "2")), "12 months")));
            String id = base.behaviourId();
            String storeBefore = sr2.storeSnapshot();
            WriteRequest updateReq = BehaviourTemplateCodec.render("R12 Managed B",
                    ndaSpec(List.of(new ProjectPair("10", "3"), new ProjectPair("10", "4")), "36 months"));

            WriteSession s = source.openWrite();
            s.read();
            sr2.failAfterAddMappingCall = 1;
            sr2.beforeInjectedAddMappingFailure = () -> sr2.project(20L, null, new IssueType(5L, id));
            WriteOutcome outcome = s.update(id, updateReq);
            sr2.beforeInjectedAddMappingFailure = null;

            assertEquals(WriteStatus.ROLLED_BACK, outcome.status());
            assertTrue(outcome.message().contains("preserved"));
            assertFalse(outcome.message().contains(PRIVATE_MARKER));
            String after = sr2.storeSnapshot();
            assertTrue("External binding preserved", after.contains("PROJECT:20:5=" + id));
            assertEquals("Everything else is back to the captured state",
                    storeBefore, after.replace("PROJECT:20:5=" + id + "\n", ""));
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void r12_plannedButNeverStartedBindingChangeIsNotOwnedByCompensation() throws Exception {
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            BehaviourSource source = new BehaviourSource(sr.plugins);
            WriteSession setup = source.openWrite();
            setup.read();
            WriteOutcome base = setup.create(BehaviourTemplateCodec.render("R12 Unstarted",
                    ndaSpec(List.of(new ProjectPair("10", "1"), new ProjectPair("10", "2")), "12 months")));
            String id = base.behaviourId();
            WriteRequest updateReq = BehaviourTemplateCodec.render("R12 Unstarted",
                    ndaSpec(List.of(new ProjectPair("10", "3"), new ProjectPair("10", "4")), "36 months"));

            WriteSession s = source.openWrite();
            s.read();
            sr.failAfterAddMappingCall = 1;
            // The first add (10:3) persists and throws; meanwhile someone adds the planned-but-never-called 10:4.
            sr.beforeInjectedAddMappingFailure = () -> sr.project(10L, null, new IssueType(4L, id));
            WriteOutcome outcome = s.update(id, updateReq);
            sr.beforeInjectedAddMappingFailure = null;

            assertEquals(WriteStatus.ROLLED_BACK, outcome.status());
            assertFalse(outcome.message().contains(PRIVATE_MARKER));
            String after = sr.storeSnapshot();
            assertTrue("Concurrent 10:4 binding kept", after.contains("PROJECT:10:4=" + id));
            assertFalse("Own 10:3 binding reverted", after.contains("PROJECT:10:3=" + id));
            assertTrue(after.contains("PROJECT:10:1=" + id) && after.contains("PROJECT:10:2=" + id));
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void r12_requestPreparationFailureMeansStepNotStartedAndConcurrentBindingSurvives() throws Exception {
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            BehaviourSource source = new BehaviourSource(sr.plugins);
            WriteSession setup = source.openWrite();
            setup.read();
            WriteOutcome base = setup.create(BehaviourTemplateCodec.render("R12 Prep",
                    ndaSpec(List.of(new ProjectPair("10", "1")), "12 months")));
            String id = base.behaviourId();
            WriteRequest updateReq = BehaviourTemplateCodec.render("R12 Prep",
                    ndaSpec(List.of(new ProjectPair("10", "1"), new ProjectPair("10", "3")), "36 months"));

            WriteSession s = source.openWrite();
            s.read();
            // Preparing the request for the only add (10:3) fails before addMapping is called;
            // meanwhile someone else binds the same pair.
            sr.failIssueTypeIdsSetterOnCall = 1;
            sr.beforeInjectedSetterFailure = () -> sr.project(10L, null, new IssueType(3L, id));
            WriteOutcome outcome = s.update(id, updateReq);
            sr.beforeInjectedSetterFailure = null;

            assertEquals(WriteStatus.ROLLED_BACK, outcome.status());
            assertFalse(outcome.message().contains(PRIVATE_MARKER));
            String after = sr.storeSnapshot();
            assertTrue("Concurrent 10:3 binding kept", after.contains("PROJECT:10:3=" + id));
            assertTrue(after.contains("PROJECT:10:1=" + id));
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void r12_serviceInheritingWriteMethodsFromNonPublicTypeIsRejectedBeforeAnyWrite() throws Exception {
        BehaviourFixture sr = new BehaviourFixture();
        BehaviourFixture.setScoped(sr);
        try {
            BehaviourSource source = new BehaviourSource(sr.plugins);
            sr.inheritedMappingWriteMethods = true;
            try {
                source.readForWrite();
                fail("Expected incompatible-structure rejection");
            } catch (ServiceException expected) {
                assertFalse(expected.getMessage().contains(PRIVATE_MARKER));
            }
            assertEquals(0, sr.writeCount);
            assertTrue(sr.configurations.isEmpty());
        } finally {
            BehaviourFixture.setScoped(null);
        }
    }

    @Test
    public void r12_stepIsStartedOnlyWhenWriteMethodWasEntered() throws Exception {
        java.lang.reflect.Method refused = Class.forName("ru.rasulov.scriptrunner.impl.inherited.HiddenWrites")
                .getDeclaredMethod("entered");
        java.lang.reflect.Method failing = BehaviourLayer1Test.class.getDeclaredMethod("failingWrite");
        java.lang.reflect.Method ok = BehaviourLayer1Test.class.getDeclaredMethod("okWrite");
        java.util.List<String> journal = new java.util.ArrayList<>();

        // IllegalAccessException: the method was never entered -> not journaled.
        try {
            BehaviourSource.invokeStep(() -> journal.add("refused"), refused,
                    new ru.rasulov.scriptrunner.impl.inherited.InheritedMappingsServiceImpl());
            fail("Expected IllegalAccessException");
        } catch (IllegalAccessException expected) {
            assertTrue(journal.isEmpty());
        }
        // IllegalArgumentException (wrong target): not entered -> not journaled.
        try {
            BehaviourSource.invokeStep(() -> journal.add("mismatch"), ok, "not a test instance");
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(journal.isEmpty());
        }
        // The method threw: it was entered -> journaled, exception propagates.
        try {
            BehaviourSource.invokeStep(() -> journal.add("threw"), failing, new BehaviourLayer1Test());
            fail("Expected InvocationTargetException");
        } catch (java.lang.reflect.InvocationTargetException expected) {
            assertEquals(List.of("threw"), journal);
        }
        BehaviourSource.invokeStep(() -> journal.add("ok"), ok, new BehaviourLayer1Test());
        assertEquals(List.of("threw", "ok"), journal);
    }

    public void failingWrite() {
        throw new IllegalStateException("boom");
    }

    public void okWrite() { }

    @Test
    public void r6_crossRuleVisibilityAndRequiredContradictionsAreRejectedWhileSafePairsAreAllowed() {
        List<ProjectPair> pairs = List.of(new ProjectPair("10", "1"));

        // 1. Same condition: rule 1 hides in then, rule 2 requires in then -> rejected
        expectThrows(IllegalArgumentException.class, () -> new ManagedSpec(1, pairs, List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(false, null, null, false, null),
                        new ActionBranch(true, null, null, false, null)),
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(null, true, null, false, null),
                        new ActionBranch(null, false, null, false, null)))));

        // 2. Compatible different conditions (FIELD + another FIELD / ROLE): both then can hold -> rejected
        expectThrows(IllegalArgumentException.class, () -> new ManagedSpec(1, pairs, List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(false, null, null, false, null),
                        new ActionBranch(true, null, null, false, null)),
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_TRIGGER_2, "YES")),
                        new ActionBranch(null, true, null, false, null),
                        new ActionBranch(null, false, null, false, null)))));
        expectThrows(IllegalArgumentException.class, () -> new ManagedSpec(1, pairs, List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(false, null, null, false, null),
                        new ActionBranch(true, null, null, false, null)),
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.role("10001")),
                        new ActionBranch(null, true, null, false, null),
                        new ActionBranch(null, false, null, false, null)))));

        // 3. Intersection of otherwise (visible=false) with then (required=true) on disjoint field values -> rejected
        expectThrows(IllegalArgumentException.class, () -> new ManagedSpec(1, pairs, List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(true, null, null, false, null),
                        new ActionBranch(false, null, null, false, null)),
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2002")),
                        new ActionBranch(null, true, null, false, null),
                        new ActionBranch(null, false, null, false, null)))));

        // 4. Intersection of then (visible=false) with otherwise (required=true) when Q has extra condition -> rejected
        expectThrows(IllegalArgumentException.class, () -> new ManagedSpec(1, pairs, List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(false, null, null, false, null),
                        new ActionBranch(true, null, null, false, null)),
                new Rule(Form.CREATE, CF_NDA_TERM,
                        List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001"), RuleCondition.role("10001")),
                        new ActionBranch(null, false, null, false, null),
                        new ActionBranch(null, true, null, false, null)))));

        // 5. Intersection of otherwise (visible=false) with otherwise (required=true) -> rejected
        expectThrows(IllegalArgumentException.class, () -> new ManagedSpec(1, pairs, List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(true, null, null, false, null),
                        new ActionBranch(false, null, null, false, null)),
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2002")),
                        new ActionBranch(null, false, null, false, null),
                        new ActionBranch(null, true, null, false, null)))));

        // 6. Safe combinations must still be allowed:
        // 6a. Same condition, aligned visible=true/required=true and visible=false/required=false
        ManagedSpec aligned = new ManagedSpec(1, pairs, List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(true, null, null, false, null),
                        new ActionBranch(false, null, null, false, null)),
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(null, true, null, false, null),
                        new ActionBranch(null, false, null, false, null))));
        assertEquals(2, aligned.rules().size());

        // 6b. Required condition implies visible condition (P subset of Q)
        ManagedSpec implied = new ManagedSpec(1, pairs, List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(true, null, null, false, null),
                        new ActionBranch(false, null, null, false, null)),
                new Rule(Form.CREATE, CF_NDA_TERM,
                        List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001"), RuleCondition.role("10001")),
                        new ActionBranch(null, true, null, false, null),
                        new ActionBranch(null, false, null, false, null))));
        assertEquals(2, implied.rules().size());

        // 6c. Mutually exclusive field values where then hides/requires and otherwise shows/makes optional
        ManagedSpec exclusive = new ManagedSpec(1, pairs, List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(false, null, null, false, null),
                        new ActionBranch(true, null, null, false, null)),
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2002")),
                        new ActionBranch(null, true, null, false, null),
                        new ActionBranch(null, false, null, false, null))));
        assertEquals(2, exclusive.rules().size());

        // 6d. Different forms (CREATE vs EDIT) do not conflict
        ManagedSpec differentForms = new ManagedSpec(1, pairs, List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(false, null, null, false, null),
                        new ActionBranch(true, null, null, false, null)),
                new Rule(Form.EDIT, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(null, true, null, false, null),
                        new ActionBranch(null, false, null, false, null))));
        assertEquals(2, differentForms.rules().size());
    }

    private static ManagedSpec ndaSpec(List<ProjectPair> pairs, String defaultTerm) {
        return new ManagedSpec(1, pairs, List.of(
                new Rule(Form.CREATE, CF_NDA_TERM, List.of(RuleCondition.field(CF_CONTRACT_TYPE, "2001")),
                        new ActionBranch(true, true, null, true, defaultTerm),
                        new ActionBranch(false, false, null, true, null))
        ));
    }

    private static Configuration findConfig(Inventory inv, String id) {
        return inv.configurations().stream().filter(c -> id.equals(c.id())).findFirst().orElseThrow();
    }

    private static <T extends Throwable> void expectThrows(Class<T> expected, Runnable action) {
        try {
            action.run();
        } catch (Throwable actual) {
            if (expected.isInstance(actual)) return;
            throw new AssertionError("Expected " + expected.getName() + " but got " + actual.getClass().getName(), actual);
        }
        fail("Expected " + expected.getName() + " to be thrown");
    }
}
