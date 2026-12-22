package app.knowrift.adapter.workspace;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class SectionContextTest {
    @Test void keepsLocalSectionAndFindsRelevantInformationAtTheEndOfAnotherSection() {
        var introduction=memory("关系模型","集合代数用于表达查询。","关系模型的背景。",0);
        var transaction=memory("事务","提交和回滚发生在归还连接之前。",
                "驱动程序实现协议。".repeat(20)+"归还连接前，应先结束事务。",100);
        var pool=memory("连接池","归还连接。","连接池提供连接复用。",200);
        String context=SectionContext.select(List.of(introduction,transaction,pool),201,210,"归还连接");
        assertTrue(context.startsWith("连接池\n连接池提供连接复用。"));
        assertTrue(context.contains("归还连接前，应先结束事务。"));
        assertFalse(context.contains("关系模型"));
    }

    @Test void compressesByCompleteSentencesWithinUtf8AndCharacterBudgets() {
        String tail="归还连接时，先结束事务。";
        String filler="背景说明".repeat(40)+"。";
        var pool=memory("连接池","归还连接。",filler.repeat(12)+tail,200);
        String context=SectionContext.select(List.of(pool),200,210,"归还连接");
        assertTrue(context.contains(tail));
        assertTrue(context.endsWith(tail));
        assertTrue(context.length()<=1500);
        assertTrue(new JsonMapper().writeValueAsString(context).getBytes(StandardCharsets.UTF_8).length<=4200);
        assertEquals("连接池",context.lines().findFirst().orElseThrow());
        assertTrue(context.lines().skip(1).allMatch(line->line.endsWith("。")));
    }

    private static SectionContext.Memory memory(String title,String text,String summary,int start) {
        return new SectionContext.Memory(new SectionContext.Section(text,title,start,start+100),summary);
    }
}
