package app.knowrift.adapter.workspace;

import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import tools.jackson.databind.json.JsonMapper;

final class MarkdownImages {
    static final int BUNDLE_LIMIT = 16_100_000;
    static final String VERSION = "markdown-ocr-v1";
    static final String GAPS = "MARKDOWN_IMAGE_GAPS:";
    private static final JsonMapper JSON = new JsonMapper();
    private static final Pattern LEGACY = Pattern.compile("^IMAGE_REFERENCES_UNPROCESSED:\\[([0-9, ]+)\\](?:\\+(\\d+))?$");
    private static final Set<String> RASTER = Set.of("png", "jpeg", "jpg", "gif", "bmp");

    record Asset(int line, int index, String state, byte[] data) {
        String id() { return line + "-" + index; }
    }
    record Preview(int line, int index, String state) {}

    private static final Pattern OCR_HEADING = Pattern.compile("图片 OCR · 原文第 ([0-9]+) 行 · 图片 ([0-9]+)");

    static app.knowrift.materials.api.Materials.ImageOrigin origin(String heading) {
        var match=OCR_HEADING.matcher(heading);
        return match.matches() ? new app.knowrift.materials.api.Materials.ImageOrigin(
                Integer.parseInt(match.group(1)),Integer.parseInt(match.group(2))) : null;
    }

    static List<Asset> assets(byte[] bytes) throws IOException {
        if (bytes == null) return List.of();
        var entries = JSON.readTree(bytes);
        if (!entries.isArray() || entries.size() > 50) throw new IOException("Invalid image bundle");
        var result = new ArrayList<Asset>();
        var seen = new HashSet<String>();
        for (var entry : entries) {
            int line = entry.path("line").asInt(0), index = entry.path("index").asInt(0);
            var state = entry.path("state").asString("");
            if (line < 1 || index < 1 || index > 50 || !Set.of("LOCAL","MISSING","UNSUPPORTED").contains(state))
                throw new IOException("Invalid image entry");
            byte[] data;
            try { data = "LOCAL".equals(state) ? java.util.Base64.getDecoder().decode(entry.path("data").asString("")) : null; }
            catch (IllegalArgumentException invalid) { throw new IOException("Invalid image encoding",invalid); }
            if ("LOCAL".equals(state) && (data == null || data.length == 0 || data.length > 4_000_000))
                throw new IOException("Invalid image data");
            var asset = new Asset(line,index,state,data);
            if (!seen.add(asset.id())) throw new IOException("Duplicate image");
            result.add(asset);
        }
        return List.copyOf(result);
    }

    private static List<Integer> lines(String reason) {
        if (reason == null) return List.of();
        var match = LEGACY.matcher(reason);
        if (!match.matches()) return List.of();
        return java.util.Arrays.stream(match.group(1).split(", ")).map(Integer::parseInt).toList();
    }

    static int skipped(String legacyReason) {
        if (legacyReason == null) return 0;
        var match = LEGACY.matcher(legacyReason);
        return match.matches() && match.group(2)!=null ? Integer.parseInt(match.group(2)) : 0;
    }

    static List<Asset> referenced(ImportFiles.Parsed original, byte[] bundle) throws IOException {
        var found = assets(bundle);
        var result = new ArrayList<Asset>();
        for (int line : lines(original.reason())) {
            var matching = found.stream().filter(a -> a.line()==line).toList();
            if (matching.isEmpty()) result.add(new Asset(line,1,bundle==null?"LEGACY":"UNSUPPORTED",null));
            else result.addAll(matching);
        }
        return result;
    }

    static ImportFiles.Parsed recognize(Path workspace, ImportFiles.Parsed original, byte[] bundle) throws IOException {
        if (bundle == null || original.reason() == null) return original;
        var assets = referenced(original,bundle);
        var valid = assets.stream().filter(a -> "LOCAL".equals(a.state()) && dimensionsSafe(a.data())).toList();
        var output = List.<String>of();
        if (!valid.isEmpty()) {
            try { output = LocalModels.ocr(workspace,valid.stream().map(Asset::data).toList()); }
            catch (IOException failed) {
                if (Thread.currentThread().isInterrupted()) throw failed;
            }
        }
        var supplemental = new StringBuilder();
        var gaps = new ArrayList<String>();
        for (var asset : assets) {
            String state = asset.state();
            if ("LOCAL".equals(state)) {
                int index = valid.indexOf(asset);
                if (index < 0) state = "UNSUPPORTED";
                else {
                    var text = index < output.size() ? output.get(index).strip() : "";
                    if (!text.isEmpty()) {
                        supplemental.append("# 图片 OCR · 原文第 ").append(asset.line())
                                .append(" 行 · 图片 ").append(asset.index()).append("\n\n")
                                .append("OCR：").append(text).append("\n");
                        continue;
                    }
                    state = "PREVIEW_ONLY";
                }
            }
            gaps.add(asset.id()+"="+state);
        }
        if (skipped(original.reason())>0) gaps.add("more="+skipped(original.reason()));
        var reason = gaps.isEmpty() ? null : GAPS+String.join(";",gaps);
        if (supplemental.isEmpty()) return new ImportFiles.Parsed(original.text(),original.fragments(),reason);
        // Reuse the normal parser for index offsets. Close any open Markdown code fence first.
        var source = original.text()+ImportFiles.closeOpenFence(original.text());
        var text = source + (source.endsWith("\n") || source.endsWith("\r") ? "" : "\n") + supplemental;
        return new ImportFiles.Parsed(text,ImportFiles.parse(text).fragments(),reason);
    }

    static List<Preview> statuses(List<Asset> assets, String reason) {
        var gaps = new java.util.HashMap<String,String>();
        if (reason!=null && reason.startsWith(GAPS)) {
            for (var field : reason.substring(GAPS.length()).split(";")) {
                var pair = field.split("=",2);
                if (pair.length==2) gaps.put(pair[0],pair[1]);
            }
        }
        return assets.stream().map(a -> new Preview(a.line(),a.index(),
                gaps.getOrDefault(a.id(), !"LOCAL".equals(a.state()) ? a.state() :
                        reason==null || reason.startsWith(GAPS) ? "RECOGNIZED" : "PREVIEW_ONLY"))).toList();
    }

    private static boolean dimensionsSafe(byte[] data) {
        try { return image(data)!=null; }
        catch (IOException | RuntimeException invalid) { return false; }
    }

    private static BufferedImage image(byte[] data) throws IOException {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                reader.setInput(input,true,true);
                int w=reader.getWidth(0), h=reader.getHeight(0);
                if (!RASTER.contains(reader.getFormatName().toLowerCase(java.util.Locale.ROOT))
                        || w<=0 || h<=0 || (long)w*h > 16_000_000) return null;

                var options=reader.getDefaultReadParam();
                int ratio=Math.max(1,Math.max(w,h)/720);
                options.setSourceSubsampling(ratio,ratio,0,0);
                return reader.read(0,options);
            } finally { reader.dispose(); }
        }
    }

    static byte[] thumbnail(Asset asset) throws IOException {
        if (!"LOCAL".equals(asset.state())) return null;
        var source = image(asset.data());
        if (source == null) return null;
        var ratio=Math.min(1.0,640.0/Math.max(source.getWidth(),source.getHeight()));
        var output=new BufferedImage(Math.max(1,(int)(source.getWidth()*ratio)),
                Math.max(1,(int)(source.getHeight()*ratio)),BufferedImage.TYPE_INT_RGB);
        var painter=output.createGraphics();
        try {
            painter.setColor(Color.WHITE);
            painter.fillRect(0,0,output.getWidth(),output.getHeight());
            painter.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            painter.drawImage(source,0,0,output.getWidth(),output.getHeight(),null);
        } finally { painter.dispose(); }
        var jpeg=new ByteArrayOutputStream();
        if (!ImageIO.write(output,"jpeg",jpeg) || jpeg.size()>350_000) throw new IOException("Invalid preview");
        return jpeg.toByteArray();
    }
}
