package app.knowrift.adapter.workspace;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class ModelProfileTest {
    private final JsonMapper json = new JsonMapper();
    private static final String OLD_KEY = "a1".repeat(16);
    private static final String NEXT_KEY = "b2".repeat(16);

    @Test void migrateAndSwitchWithoutSharingCredentialsOrVersions(@TempDir Path temp) throws Exception {
        var file = temp.resolve("workspace.sqlite3");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = c.createStatement()) {
            for (var name : List.of("V1__workspace.sql", "V2__workspace_materials.sql")) {
                try (var resource = getClass().getResourceAsStream("/db/" + name)) {
                    for (var statement : new String(resource.readAllBytes(), StandardCharsets.UTF_8)
                            .split("\n-- knowrift:statement\n")) sql.execute(statement);
                }
            }
            sql.execute("PRAGMA application_id=0x4b4e5246");
            sql.execute("PRAGMA user_version=2");
            sql.execute("INSERT INTO service_config_version VALUES('dialogue',1,'DeepSeek','https://api.deepseek.com','deepseek-flash','" + OLD_KEY + "',1,1)");
        }
        var settings = new ModelSettings(WorkspaceDatabase.open(file));
        var legacy = call(settings,Map.of("op","read"));
        assertEquals("legacy",legacy.get("profileId"));
        assertEquals(OLD_KEY,legacy.get("credentialRef"));
        assertEquals(1L,legacy.get("configVersion"));
        var other = save(settings,"",0,"备用","DeepSeek","https://api.deepseek.com","deepseek-flash","replace",NEXT_KEY);
        var otherId=(String)other.get("profileId");
        assertNotNull(otherId,other.toString());
        var unsupported=save(settings,"",0,"其他","Other","https://example.invalid","other","keep","");
        var unsupportedId=(String)unsupported.get("profileId");
        assertEquals("PRACTICE_PROFILE_UNAVAILABLE",activate(settings,unsupportedId,1,1).get("code"));
        var list=call(settings,Map.of("op","list"));
        assertEquals(3,((List<?>) list.get("profiles")).size());
        assertTrue(((List<?>)list.get("retainedCredentials")).containsAll(List.of(OLD_KEY,NEXT_KEY)));
        assertEquals("CREDENTIAL_ACTION_REQUIRED",
            save(settings,otherId,1,"备用","DeepSeek","https://example.invalid","deepseek-flash","keep","").get("code"));
        var edited=save(settings,otherId,1,"备用改名","DeepSeek","https://api.deepseek.com","deepseek-flash","keep","");
        assertEquals(2L,edited.get("profileRevision"));
        assertEquals(1L,call(settings,Map.of("op","read")).get("configVersion"));
        assertEquals("STALE_CONFIG",activate(settings,otherId,1,1).get("code"));
        assertEquals(2L,activate(settings,otherId,2,1).get("activeVersion"));
        var current=call(settings,Map.of("op","read"));
        assertEquals(NEXT_KEY,current.get("credentialRef"));
        assertEquals(false,current.get("enabled"));
        assertEquals("STALE_CONFIG",call(settings,Map.of("op","enable","enabled",true,"configVersion",1)).get("code"));

        settings = new ModelSettings(WorkspaceDatabase.open(file));
        assertEquals(otherId,call(settings,Map.of("op","read")).get("profileId"));
        assertEquals(3L,activate(settings,"legacy",1,2).get("activeVersion"));
        assertEquals(OLD_KEY,call(settings,Map.of("op","read")).get("credentialRef"));
    }

    private Map<String,Object> call(ModelSettings model, Map<String,?> values) throws Exception {
        return model.handle(json.valueToTree(values));
    }
    private Map<String,Object> activate(ModelSettings model,String id,long rev,long current) throws Exception {
        return call(model,Map.of("op","activate","profileId",id,"profileRevision",rev,"configVersion",current));
    }
    private Map<String,Object> save(ModelSettings settings,String id,long rev,String name,String provider,
                                     String endpoint,String model,String action,String credential) throws Exception {
        return call(settings,Map.of("op","save","profileId",id,"profileRevision",rev,"name",name,"provider",provider,
            "endpoint",endpoint,"model",model,"keyAction",action,"credentialRef",credential));
    }
}
