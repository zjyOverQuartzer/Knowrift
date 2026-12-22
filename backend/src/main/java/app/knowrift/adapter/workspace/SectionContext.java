package app.knowrift.adapter.workspace;

import java.nio.charset.StandardCharsets;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.json.JsonMapper;

/** Selects local chapter memories without another model request. */
final class SectionContext {
    private static final int MAX_CHARS=1500, MAX_JSON_BYTES=4200, RELATED_SECTIONS=3;
    private static final Pattern TERM=Pattern.compile("\\p{IsHan}{2,}|[a-z0-9_]{2,}");
    private static final JsonMapper JSON=new JsonMapper();
    record Section(String text,String heading,int start,int end) {}
    record Memory(Section section,String summary) {
        boolean overlaps(int start,int end) { return start<section.end() && section.start()<end; }
    }
    private record Ranked(int index,Memory memory,boolean local,double score) {}

    static String select(List<Memory> memories,int start,int end,String query) {
        var wanted=terms(query);
        var frequency=new HashMap<String,Integer>();
        var candidates=new ArrayList<Set<String>>(memories.size());
        for (var memory : memories) {
            var words=terms(memory.section.heading()+"\n"+memory.section.text()+"\n"+memory.summary);
            candidates.add(words);
            words.forEach(word -> frequency.merge(word,1,Integer::sum));
        }
        var ranking=new ArrayList<Ranked>();
        for (int i=0;i<memories.size();i++) {
            var memory=memories.get(i);
            boolean local=memory.overlaps(start,end);
            double score=relevance(candidates.get(i),wanted,frequency,memories.size());
            if (local || score>0) ranking.add(new Ranked(i,memory,local,score));
        }
        ranking.sort(Comparator.comparing(Ranked::local).reversed()
                .thenComparing(Comparator.comparingDouble(Ranked::score).reversed()).thenComparingInt(Ranked::index));
        var result=new StringBuilder();
        int related=0;
        for (var candidate : ranking) {
            if (!candidate.local() && related>=RELATED_SECTIONS) break;
            var memory=candidate.memory();
            String summary=memory.summary().strip();
            String heading=memory.section.heading().strip();
            String prefix=heading.isEmpty() ? "" : heading+"\n";
            if (summary.isEmpty()) continue;
            if (append(result,prefix+summary)) {
                if (!candidate.local()) related++;
                continue;
            }
            // Prefer relevant complete sentences and emit the selected sentences in their original order.
            var sentences=sentences(summary);
            var order=new ArrayList<Integer>();
            for (int i=0;i<sentences.size();i++) order.add(i);
            order.sort(Comparator.comparingDouble((Integer i)->relevance(terms(sentences.get(i)),wanted,frequency,memories.size()))
                    .reversed().thenComparingInt(Integer::intValue));
            var kept=new java.util.TreeSet<Integer>();
            for (int i : order) {
                kept.add(i);
                if (!fits(result,prefix+join(sentences,kept))) kept.remove(i);
            }
            if (!kept.isEmpty() && append(result,prefix+join(sentences,kept)) && !candidate.local()) related++;
        }
        return result.toString();
    }

    private static List<String> sentences(String text) {
        var result=new ArrayList<String>();
        var iterator=BreakIterator.getSentenceInstance(Locale.SIMPLIFIED_CHINESE);
        for (String line : text.split("\\R")) {
            iterator.setText(line);
            for (int start=iterator.first(), end=iterator.next();end!=BreakIterator.DONE;start=end,end=iterator.next()) {
                String sentence=line.substring(start,end).strip();
                if (!sentence.isEmpty()) result.add(sentence);
            }
        }
        return result;
    }

    private static String join(List<String> sentences,Set<Integer> kept) {
        return String.join("\n",kept.stream().map(sentences::get).toList());
    }

    private static boolean append(StringBuilder result,String item) {
        if (!fits(result,item)) return false;
        if (!result.isEmpty()) result.append('\n');
        result.append(item);
        return true;
    }

    private static boolean fits(StringBuilder result,String item) {
        int separator=result.isEmpty() ? 0 : 1;
        if (result.length()+separator+item.length()>MAX_CHARS) return false;
        String merged=result+(separator==0 ? "" : "\n")+item;
        return JSON.writeValueAsString(merged).getBytes(StandardCharsets.UTF_8).length<=MAX_JSON_BYTES;
    }

    private static double relevance(Set<String> candidate,Set<String> query,Map<String,Integer> frequency,int size) {
        double score=0;
        for (String term : query)
            if (candidate.contains(term)) score+=Math.log1p((double)size/Math.max(1,frequency.getOrDefault(term,1)));
        return score;
    }

    private static Set<String> terms(String text) {
        var result=new HashSet<String>();
        var matches=TERM.matcher(text.toLowerCase(Locale.ROOT));
        while (matches.find()) {
            String word=matches.group();
            int[] units=word.codePoints().toArray();
            if (Character.UnicodeScript.of(units[0])!=Character.UnicodeScript.HAN) result.add(word);
            else for (int i=0;i+1<units.length;i++) result.add(new String(units,i,2));
        }
        return result;
    }
}
