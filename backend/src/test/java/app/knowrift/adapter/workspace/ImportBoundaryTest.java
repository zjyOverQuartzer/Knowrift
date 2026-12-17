package app.knowrift.adapter.workspace;

import java.io.IOException;
import java.nio.file.*;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class ImportBoundaryTest {
    @Test void bytesAreCheckedPerFile(@TempDir Path temp) throws Exception {
        var root=temp.toRealPath();
        var mapper=new JsonMapper();
        var files=new ImportFiles(root,"local","ab".repeat(32),mapper);
        var inbox=Files.createDirectories(root.resolve("material-inbox/local"));
        var id="b".repeat(32);
        for(int size:new int[]{9999999,10000000,10000001}) {
            var bytes=new byte[size];
            var hash=ImportFiles.sha(bytes);
            Files.write(inbox.resolve(id+".md"),bytes);
            for(String name:new String[]{"课程.md","课程.pdf","课程.docx","课程.doc","课程.png"}) {
                var manifest=new ImportFiles.Manifest("P",name,size,hash);
                var data=mapper.writeValueAsBytes(manifest);
                Files.write(inbox.resolve(id+".json"),data);
                var ref=id+"."+HexFormat.of().formatHex(files.sign(id,data));
                if(size>10000000 || name.endsWith("png")) {
                    assertThrows(IOException.class,()->files.authorize("P",ref));
                } else {
                    assertEquals(manifest,files.authorize("P",ref));
                    assertEquals(size,files.verifyStaged(ref,manifest).length);
                }
                assertThrows(IOException.class,()->files.authorize("other",ref));
            }
        }
    }
}
