package ru.rasulov.common.impl.drafts;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class DraftMaskTest {
    @Test public void masksGroovyAssignmentsWithoutLosingEscapesOrSurroundingCode() {
        String source = "def jiraToken = 'a \\'quoted\\' value'; def x = 1\r\n"
                + "def DB_PASSWORD = \"p\\\"ass\" + 'word'\r\n"
                + "def fields = [api_key: VerySecret99, 'clientSecret': 'hidden', project: 'Тест']\r\n"
                + "props['pwd'] = /pass\\/word/; setPassword($/other value/$)\r\n"
                + "return issue.summary";
        assertEquals("def jiraToken = '[REDACTED]'; def x = 1\r\n"
                + "def DB_PASSWORD = \"[REDACTED]\" + '[REDACTED]'\r\n"
                + "def fields = [api_key: [REDACTED], 'clientSecret': '[REDACTED]', project: 'Тест']\r\n"
                + "props['pwd'] = /[REDACTED]/; setPassword($/[REDACTED]/$)\r\n"
                + "return issue.summary", DraftMask.mask(source));
    }

    @Test public void masksCredentialsInRequestsAndFreeText() {
        assertEquals("request.header('Authorization', '[REDACTED]')\n"
                + "client.basicAuth('svc', '[REDACTED]')\n"
                + "headers = ['X-API-Key': '[REDACTED]']\n"
                + "Проверка: Authorization: Bearer [REDACTED]; Basic [REDACTED]\n"
                + "{\"access_token\":\"[REDACTED]\",\"name\":\"svc\"}",
                DraftMask.mask("request.header('Authorization', 'Bearer abc123')\n"
                        + "client.basicAuth('svc', 'secret pass')\n"
                        + "headers = ['X-API-Key': 'hp-322']\n"
                        + "Проверка: Authorization: Bearer t-0.k+3/n=; Basic dXNlcjpwYXNzMTIzNA==\n"
                        + "{\"access_token\":\"abcdef\",\"name\":\"svc\"}"));
    }

    @Test public void masksUrlUserInfoAndSignedParametersButKeepsTargetAndOrdinaryParameters() {
        assertEquals("'https://[REDACTED]@jira.local/path?project=ABC&token=[REDACTED]&id=42'",
                DraftMask.mask("'https://svc:p%40ss@jira.local/path?project=ABC&token=some-value&id=42'"));
        assertEquals("https://[REDACTED]@git.local/api?key=[REDACTED]&X-Amz-Signature=[REDACTED]",
                DraftMask.mask("https://access-code@git.local/api?key=a+b=&X-Amz-Signature=c0ffee"));
        assertEquals("https://hooks.slack.com/services/[REDACTED]",
                DraftMask.mask("https://hooks.slack.com/services/T041/B035/aBcDeFg"));
    }

    @Test public void masksStandaloneScalarsEvenWithoutAKey() {
        for (String token : new String[]{"ghp_AbCdEfGhIjKlMnOpQrStUvWxYz123456", "github_pat_12345_xyz",
                "glpat-ABCDE_012345", "xoxb-123456789-abc", "AKIAIOSFODNN7EXAMPLE", "sk-proj-012345_ABC",
                "AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.aB_8-zz"}) {
            assertEquals("[REDACTED]", DraftMask.mask(token));
        }
        assertEquals("Bearer [REDACTED]", DraftMask.mask("Bearer Abc-XYZ"));
    }

    @Test public void masksMultilineLiteralsAndPemBlocksIncludingUnparseableDrafts() {
        String source = "def privateKey = '''line 1\n'line 2'\n'''\n"
                + "def secret = \"\"\"текст\n\"пароль\"\"\"\n"
                + "-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEA\n-----END RSA PRIVATE KEY-----\n"
                + "return 'Готово'\n-----BEGIN OPENSSH PRIVATE KEY-----\ntruncated";
        assertEquals("def privateKey = '''[REDACTED]'''\n"
                + "def secret = \"\"\"[REDACTED]\"\"\"\n"
                + "[REDACTED]\nreturn 'Готово'\n[REDACTED]", DraftMask.mask(source));
        assertEquals("password = '[REDACTED]", DraftMask.mask("password = 'unterminated"));
    }

    @Test public void preservesOrdinaryGroovyIdentifiersComparisonsAndDocumentation() {
        String source = "// Basic Authentication. Не выводить пароль.\n"
                + "def key = issue.key; def projectKey = 'TEST'; def tokenCount = 0\n"
                + "def path = 'https://jira.local/browse/TEST-42?projectKey=TEST'\n"
                + "def label = 'desk-top'; def secretariat = 'Проверка'\n"
                + "def apiKey = null; def token = System.getenv('JIRA_TOKEN')\n"
                + "return token == null || password != null";
        assertEquals(source, DraftMask.mask(source));
    }

    @Test public void preservesLogLabelsAndLimitsUnterminatedSingleLineValues() {
        for (String line : new String[]{"log.warn(\"Invalid password: \" + e.message); def a = 'keep'; return a",
                "def msg = \"Token: \" + tok + \" end\"; return 'visible'",
                "log.warn(\"Login failed, password: \" + pwd)",
                "log.warn(\"user=\" + u + \", password=\" + p); return 'visible'",
                "log.warn(\"user=x; password: \" + pwd)"}) {
            assertEquals(line, DraftMask.mask(line));
        }
        assertEquals("\"Token: \" + '[REDACTED]'", DraftMask.mask("\"Token: \" + 'abc123'"));
        assertEquals("{\"password\":\"[REDACTED]\"}", DraftMask.mask("{\"password\":\"+abc123\"}"));
        for (String quote : new String[]{"'", "\"", "/", "\\\""}) {
            assertEquals("pw = " + quote + "[REDACTED]\r\nreturn 'visible'",
                    DraftMask.mask("pw = " + quote + "secret\r\nreturn 'visible'"));
        }
        for (String quote : new String[]{"'''", "\"\"\"", "$/"}) {
            assertEquals("pw = " + quote + "[REDACTED]", DraftMask.mask("pw = " + quote + "secret\nmore"));
        }
    }

    @Test public void preservesOrdinarySuffixesAndEncodedLabels() {
        for (String line : new String[]{"def sacred = 'not secret'", "def jqlPat = 'project = X'",
                "def compatPAT = issue.key", "'Status: Open'.bytes.encodeBase64()", "def upw = 'keep'"}) {
            assertEquals(line, DraftMask.mask(line));
        }
    }

    @Test public void masksClosedSlashyAndContinuedStringsWithoutSwallowingFollowingCode() {
        assertEquals("def password = /[REDACTED]/; return 42",
                DraftMask.mask("def password = /multi\nline secret/; return 42"));
        assertEquals("def password = /[REDACTED]/; return 42",
                DraftMask.mask("def password = /multi\\/part\r\nline secret/; return 42"));
        for (String newline : new String[]{"\n", "\r\n", "\r"}) {
            for (String quote : new String[]{"'", "\""}) {
                assertEquals("def password = " + quote + "[REDACTED]" + quote + "; return 42",
                        DraftMask.mask("def password = " + quote + "a" + '\\' + newline
                                + "continued secret" + quote + "; return 42"));
            }
        }
    }

    @Test public void masksDataCenterCredentialsAndBasicAuthLiterals() {
        for (String name : new String[]{"jiraPat", "bitbucketPAT", "cred", "creds", "pw", "passphrase",
                "jiraCred", "userCreds", "dbPw", "DB_PW", "jira_pat"}) {
            assertEquals("def " + name + " = '[REDACTED]'", DraftMask.mask("def " + name + " = 'svc:P@ssw0rd'"));
        }
        assertEquals("def jiraPat = '[REDACTED]'", DraftMask.mask("def jiraPat = 'NjM4MzQ1...'"));
        assertEquals("{\"jiraPat\":\"[REDACTED]\"}", DraftMask.mask("{\"jiraPat\":\"NjM4MzQ1...\"}"));
        assertEquals("Base64.encoder.encodeToString('[REDACTED]'.bytes)",
                DraftMask.mask("Base64.encoder.encodeToString('svc:P@ssw0rd'.bytes)"));
        assertEquals("\"[REDACTED]\".bytes.encodeBase64().toString()",
                DraftMask.mask("\"svc:P@ssw0rd\".bytes.encodeBase64().toString()"));
        assertEquals("jdbc:oracle:thin:[REDACTED]@db:1521/x", DraftMask.mask("jdbc:oracle:thin:app/Secr3t@db:1521/x"));
    }

    @Test public void masksLongEscapedLiteralsAndRepeatedUnclosedKeyHeaders() {
        String escaped = "\\\"".repeat(24_980);
        assertEquals("token=\"[REDACTED]\"; return 42", DraftMask.mask("token=\"" + escaped + "\"; return 42"));
        assertEquals("[REDACTED]", DraftMask.mask("-----BEGIN PRIVATE KEY-----\n".repeat(1_750)));
    }
}
