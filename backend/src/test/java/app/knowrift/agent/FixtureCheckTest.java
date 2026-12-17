package app.knowrift.agent;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class FixtureCheckTest {
    @Test void preparesAndChecksBothAnswers() {
        var calls = new java.util.ArrayList<String>();
        var check = new FixtureCheck(receiver -> prompt -> {
            calls.add(prompt);
            return receiver.complete(prompt);
        });
        String markdown = "# 知隙检验夹具\r\n\r\n进程拥有独立的地址空间。\r\n\r\n同一进程的线程共享地址空间。\r\n";
        var items = check.prepare(markdown);
        assertEquals(2, items.size());
        for (var item : items) {
            var result = check.evaluate(markdown, item.prompt(), item.requirement(), item.requirement() + "。");
            assertEquals(item.requirement() + "。", result.answer().quote());
            assertEquals("SUPPORTED", result.status());
            result.source().verify(markdown);
        }
        assertThrows(IllegalArgumentException.class, () -> check.prepare("# other"));
        assertEquals(6, calls.size());
        assertFalse(calls.get(4).contains(items.get(1).sourceQuote()));
        assertFalse(calls.get(5).contains(items.get(0).sourceQuote()));
        assertTrue(calls.subList(4, 6).stream().allMatch(call -> call.contains("EVALUATE")));
    }

    @Test void rejectsForgedSuccessAndAcceptsSourceWording() {
        String markdown = "# 知隙检验夹具\n\n进程拥有独立的地址空间。\n\n同一进程的线程共享地址空间。";
        var check = new FixtureCheck(receiver -> receiver);
        var forged = new FixtureCheck(receiver -> prompt -> receiver.complete(prompt).replace("INCORRECT", "SUPPORTED"));
        var items = check.prepare(markdown);
        for (var item : items) {
            assertEquals("SUPPORTED", check.evaluate(markdown, item.prompt(), item.requirement(),
                    "  " + item.sourceQuote() + "  ").status());
        }
        var first = items.get(0);
        assertThrows(IllegalArgumentException.class, () -> forged.evaluate(markdown,
                first.prompt(), first.requirement(), "不同进程共享同一个地址空间。"));
    }

    @Test void classifiesIncompleteIncorrectAndUnknownAnswers() {
        var check = new FixtureCheck(receiver -> receiver);
        String markdown = "# 知隙检验夹具\n\n进程拥有独立的地址空间。\n\n同一进程的线程共享地址空间。";
        var items = check.prepare(markdown);
        String[][] examples = {
            {"进程有地址空间。", "INCOMPLETE"}, {"不同进程共享同一个地址空间。", "INCORRECT"},
            {"进程不拥有独立的地址空间。", "INCORRECT"}, {"进程各有独立的地址空间，但不同进程共享同一个地址空间。", "UNCERTAIN"},
            {"同一进程内的线程各有独立的地址空间。", "INCORRECT"}, {"线程共享资源。", "INCOMPLETE"},
            {"同一进程的线程不共享地址空间。", "INCORRECT"}, {"同一进程内的线程共享地址空间，但线程各有独立的地址空间。", "UNCERTAIN"}
        };
        for (int i = 0; i < examples.length; i++) {
            var item = items.get(i < 4 ? 0 : 1);
            var result = check.evaluate(markdown, item.prompt(), item.requirement(), examples[i][0]);
            assertEquals(examples[i][1], result.status());
            assertEquals(examples[i][0], result.answer().quote());
            assertFalse(result.detail().isBlank());
        }
    }
}
