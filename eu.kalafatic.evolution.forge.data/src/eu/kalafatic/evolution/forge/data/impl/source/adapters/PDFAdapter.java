package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;

/**
 * Conservative PDF text adapter. Extracts text from uncompressed or FlateDecode content
 * streams using PDF text-showing operators (Tj/TJ), including literal strings and
 * UTF-16BE/UTF-16LE BOM-prefixed hex strings. This is NOT a full PDF renderer: scanned/image
 * PDFs (requiring OCR) and encrypted PDFs are explicitly rejected with diagnostics;
 * multi-column layout, tables and custom CID/ToUnicode font encodings are not reconstructed
 * or guessed. Extraction confidence is recorded as partial (0.5) with explicit warnings.
 */
public class PDFAdapter implements DatasetSourceAdapter {

    private static final Pattern STREAM = Pattern.compile(
            "(?<!end)stream(?:\\r\\n|\\n|\\r)(.*?)(?:\\r\\n|\\n|\\r)?endstream", Pattern.DOTALL);
    private static final long MAX_PDF_BYTES = Long.getLong("evolution.dataset.pdf.maxBytes", 128L * 1024 * 1024);
    private static final Pattern ENCRYPT = Pattern.compile("/Encrypt\\s+\\d+\\s+\\d+\\s+R");
    private static final Pattern OBJSTM = Pattern.compile("/Type\\s*/ObjStm");
    private static final Pattern EMBEDDED_FONT = Pattern.compile("/FontFile[23]?\\b");
    private static final Pattern IMAGE = Pattern.compile("/Subtype\\s*/Image\\b");
    private static final Pattern PAGE = Pattern.compile("/Type\\s*/Page\\b");
    private static final Pattern TO_UNICODE = Pattern.compile("/ToUnicode\\s+\\d+\\s+\\d+\\s+R");
    private static final Pattern CID_FONT = Pattern.compile("/Subtype\\s*/Type0\\b|/Encoding\\s*/Identity-[HV]\\b|/CIDFontType[02]\\b");

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory()) return false;
        return AdapterSupport.ext(f).equals("pdf") || "PDF".equalsIgnoreCase(item.getType());
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        boolean magic = f != null && f.isFile() && AdapterSupport.hasMagic(f, '%', 'P', 'D', 'F');
        return AdapterSupport.inspect(item, "PDFAdapter", "pdf", "application/pdf", magic,
                magic ? "PDF document (text-stream extraction; no OCR)" : "Missing or invalid PDF signature");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        File file = new File(item.getPath());
        if (!file.isFile() || !AdapterSupport.hasMagic(file, '%', 'P', 'D', 'F')) {
            context.log("[forge.dataset] [PDFAdapter] Rejected non-PDF or missing file: " + item.getPath());
            return samples;
        }
        LargeDocumentChunker.requireWithinSafeInMemory(file, "PDFAdapter");
        if (file.length() > MAX_PDF_BYTES) {
            throw new AdapterSupport.ResourceLimitException("PDFAdapter: PDF exceeds configured max size: "
                    + file.getName() + " (" + file.length() + " bytes > " + MAX_PDF_BYTES + ")");
        }
        byte[] raw = Files.readAllBytes(file.toPath());
        String latin = new String(raw, StandardCharsets.ISO_8859_1);

        boolean encrypted = ENCRYPT.matcher(latin).find();
        if (encrypted) {
            context.log("[forge.dataset] [PDFAdapter] Encrypted PDF unsupported (no password/decryption support): " + file.getName());
            return samples;
        }
        int pages = count(PAGE, latin);
        boolean embeddedFonts = EMBEDDED_FONT.matcher(latin).find();
        boolean compressedObjectStreams = OBJSTM.matcher(latin).find();
        boolean hasImageObjects = IMAGE.matcher(latin).find();
        boolean toUnicodeMaps = TO_UNICODE.matcher(latin).find();
        boolean cidFonts = CID_FONT.matcher(latin).find();
        String pdfVersion = "unknown";
        if (latin.startsWith("%PDF-")) {
            int nl = latin.indexOf('\n');
            pdfVersion = latin.substring(5, Math.min(latin.length(), nl > 0 ? nl : 16)).trim();
        }

        StringBuilder text = new StringBuilder();
        Matcher sm = STREAM.matcher(latin);
        int streams = 0, decodedStreams = 0, unsupportedFilterStreams = 0;
        int[] undecodableHex = new int[]{0};
        while (sm.find()) {
            streams++;
            String dict = latin.substring(Math.max(0, sm.start() - 512), sm.start());
            byte[] content = sm.group(1).getBytes(StandardCharsets.ISO_8859_1);
            byte[] decoded;
            if (dict.contains("/FlateDecode")) {
                decoded = inflate(content);
                if (decoded == null) {
                    unsupportedFilterStreams++;
                    continue;
                }
                decodedStreams++;
            } else if (dict.contains("/Filter")) {
                // DCT/JBIG2/CCITT/LZW/etc. are not decoded.
                unsupportedFilterStreams++;
                continue;
            } else {
                decoded = content;
            }
            String s = new String(decoded, StandardCharsets.ISO_8859_1);
            extractTextOperators(s, text, undecodableHex);
        }
        int undecodableHexCount = undecodableHex[0];
        String out = text.toString().replaceAll("[ \\t]+", " ").replaceAll(" *\\n *", "\n")
                .replaceAll("\\n{3,}", "\n\n").trim();
        if (out.isEmpty()) {
            List<String> reasons = new ArrayList<>();
            if (hasImageObjects || unsupportedFilterStreams > 0 && pages > 0) {
                reasons.add("scanned/image-only PDF requires OCR (not available)");
            }
            if (compressedObjectStreams) reasons.add("compressed object streams (PDF 1.5+)");
            if (embeddedFonts) reasons.add("embedded/custom font encodings");
            if (cidFonts) reasons.add("CID/Type0 fonts requiring CMap decoding (detected, not decoded)");
            if (toUnicodeMaps) reasons.add("ToUnicode maps detected but not decoded");
            if (reasons.isEmpty()) reasons.add("no supported literal/UTF-16 text operators found");
            context.log("[forge.dataset] [PDFAdapter] No extractable text in " + file.getName()
                    + " (streams=" + streams + ", pages~" + pages + ", embeddedFonts=" + embeddedFonts
                    + "); unsupported: " + String.join(", ", reasons));
            return samples;
        }
        NormalizedSample sample = AdapterSupport.textSample(out, file, "pdf", "application/pdf", 0.5, null,
                AdapterSupport.map("structure", Map.of("streams", streams, "decodedStreams", decodedStreams,
                        "pagesApprox", pages)));
        sample.getMetadata().put("pdfSupportLevel", "PARTIAL");
        sample.getMetadata().put("pdfExtractionMethod", "literal-and-utf16-text-operators");
        sample.getMetadata().put("ocrAvailable", false);
        sample.getMetadata().put("pdfEmbeddedFontsDetected", embeddedFonts);
        sample.getMetadata().put("pdfCompressedObjectStreamsDetected", compressedObjectStreams);
        sample.getMetadata().put("pdfImageObjectsDetected", hasImageObjects);
        sample.getMetadata().put("pdfUndecodableHexStrings", undecodableHexCount);
        sample.getMetadata().put("pdfVersion", pdfVersion);
        sample.getMetadata().put("pdfPageCountApprox", pages);
        sample.getMetadata().put("pdfTextChars", out.length());
        sample.getMetadata().put("pdfUnicodeTextDetected", out.codePoints().anyMatch(cp -> cp > 0x7F));
        sample.getMetadata().put("pdfToUnicodeMapsDetected", toUnicodeMaps);
        sample.getMetadata().put("pdfCIDFontsDetected", cidFonts);
        sample.getMetadata().put("pdfReadingOrder", "content-stream-order; multi-column/table reading order is not reconstructed");
        sample.getMetadata().put("pdfHeaderFooterHandling", "preserved in extracted text (not classified or removed)");
        sample.getMetadata().put("pdfTablesReconstructed", false);
        sample.getMetadata().put("pdfPageCoverage", "all direct content streams scanned; page association is approximate");
        sample.getMetadata().put("pdfUnsupportedFeatures", List.of(
                "OCR/scanned-image pages", "encrypted PDFs", "custom CID/ToUnicode font encodings",
                "ASCII/CID hex strings without UTF-16 BOM", "multi-column reading order and table reconstruction",
                "DCT/JBIG2/CCITT/LZW image filters and embedded attachments"));
        CanonicalSampleMetadata.addTransformation(sample, "pdf-text-stream-extract");
        CanonicalSampleMetadata.addWarning(sample,
                "Basic PDF text-stream extraction: no OCR (scanned pages unsupported), "
                        + "no multi-column reading-order, table or font-based layout reconstruction.");
        if (embeddedFonts) CanonicalSampleMetadata.addWarning(sample, "PDF contains embedded fonts; custom encodings are not decoded");
        if (compressedObjectStreams) CanonicalSampleMetadata.addWarning(sample, "PDF contains compressed object streams (PDF 1.5+); only direct content streams were inspected");
        if (undecodableHexCount > 0) CanonicalSampleMetadata.addWarning(sample, undecodableHexCount + " hex string(s) without UTF-16 BOM were not decoded");
        if (toUnicodeMaps) CanonicalSampleMetadata.addWarning(sample, "PDF contains ToUnicode CMaps; mapping tables are not decoded, extracted text may be incomplete");
        if (cidFonts) CanonicalSampleMetadata.addWarning(sample, "PDF contains CID/Type0 fonts; CMap decoding is not implemented");
        samples.add(sample);
        context.log("[forge.dataset] [PDFAdapter] Extracted " + out.length() + " chars from "
                + file.getName() + " (streams=" + streams + ", decoded=" + decodedStreams
                + ", pages~" + pages + ", embeddedFonts=" + embeddedFonts + ")");
        return samples;
    }

    private static int count(Pattern p, String s) {
        Matcher m = p.matcher(s);
        int c = 0;
        while (m.find()) c++;
        return c;
    }

    private static byte[] inflate(byte[] input) {
        try {
            Inflater inf = new Inflater();
            inf.setInput(input);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            while (!inf.finished()) {
                int n;
                try {
                    n = inf.inflate(buf);
                } catch (Exception e) {
                    break;
                }
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break;
                } else {
                    bos.write(buf, 0, n);
                    if (bos.size() > 32 * 1024 * 1024) break; // bounded per-stream expansion
                }
            }
            inf.end();
            return bos.size() > 0 ? bos.toByteArray() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Single-pass PDF content-stream token scanner. Recognizes literal strings (with
     * escapes/octal/UTF-16 BOM), hex strings with UTF-16 BOM, arrays and text positioning
     * operators (Tj/TJ/Td/TD/T* /Tm/ET). Hex strings without a UTF-16 BOM are skipped rather
     * than guessed (custom CID encodings must not be fabricated as text).
     */
    private void extractTextOperators(String content, StringBuilder out, int[] undecodableHex) {
        int len = content.length();
        int i = 0;
        List<String> tokenStrings = new ArrayList<>();
        boolean inArray = false;
        while (i < len) {
            char c = content.charAt(i);
            if (c == '%') {
                while (i < len && content.charAt(i) != '\n' && content.charAt(i) != '\r') i++;
                continue;
            }
            if (c == '(') {
                int start = i + 1;
                int depth = 1;
                i++;
                StringBuilder raw = new StringBuilder();
                while (i < len && depth > 0) {
                    char ch = content.charAt(i);
                    if (ch == '\\' && i + 1 < len) {
                        raw.append(ch).append(content.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    if (ch == '(') { depth++; raw.append(ch); }
                    else if (ch == ')') {
                        depth--;
                        if (depth > 0) raw.append(ch);
                    } else {
                        raw.append(ch);
                    }
                    i++;
                }
                String decoded = decodeLiteralBytes(unescapePdfLiteralToBytes(raw.toString()));
                if (!decoded.isEmpty()) tokenStrings.add(decoded);
                continue;
            }
            if (c == '<') {
                if (i + 1 < len && content.charAt(i + 1) == '<') { i += 2; continue; }
                int end = content.indexOf('>', i + 1);
                if (end < 0) break;
                String hex = content.substring(i + 1, end).replaceAll("\\s+", "");
                i = end + 1;
                String decoded = decodeHexWithUtf16Bom(hex);
                if (decoded == null) {
                    if (!hex.isEmpty()) undecodableHex[0]++;
                } else if (!decoded.isEmpty()) {
                    tokenStrings.add(decoded);
                }
                continue;
            }
            if (c == '>') { i++; continue; }
            if (c == '[') { inArray = true; i++; continue; }
            if (c == ']') { inArray = false; i++; continue; }
            if (Character.isLetter(c) || c == '*' || c == '\'') {
                int start = i;
                i++;
                while (i < len && (Character.isLetterOrDigit(content.charAt(i)) || content.charAt(i) == '*')) i++;
                String op = content.substring(start, i);
                if ("Tj".equals(op) || "TJ".equals(op)) {
                    if (!tokenStrings.isEmpty()) {
                        for (String t : tokenStrings) out.append(t);
                        out.append('\n');
                        tokenStrings.clear();
                    }
                } else if ("Td".equals(op) || "TD".equals(op) || "T*".equals(op) || "Tm".equals(op) || "ET".equals(op)) {
                    if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                }
                continue;
            }
            i++;
        }
    }

    private static String decodeLiteralBytes(byte[] bytes) {
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        return decodeByteText(bytes);
    }

    private static String decodeByteText(byte[] bytes) {
        String utf8 = tryStrictUtf8(bytes);
        if (utf8 != null) return utf8;
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    private static String tryStrictUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static String decodeHexWithUtf16Bom(String hex) {
        if (hex == null || hex.isEmpty() || (hex.length() % 2) != 0) return null;
        byte[] bytes = new byte[hex.length() / 2];
        try {
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        return null; // unsupported hex/CID string without BOM: do not fabricate text
    }

    private static byte[] unescapePdfLiteralToBytes(String s) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                bos.write(c & 0xFF);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'n': bos.write('\n'); break;
                case 'r': bos.write('\r'); break;
                case 't': bos.write('\t'); break;
                case 'b': bos.write('\b'); break;
                case 'f': bos.write('\f'); break;
                case '(': bos.write('('); break;
                case ')': bos.write(')'); break;
                case '\\': bos.write('\\'); break;
                case '\n': break;
                case '\r': if (i + 1 < s.length() && s.charAt(i + 1) == '\n') i++; break;
                default:
                    if (n >= '0' && n <= '7') {
                        int val = n - '0';
                        int count = 1;
                        while (count < 3 && i + 1 < s.length() && s.charAt(i + 1) >= '0' && s.charAt(i + 1) <= '7') {
                            val = val * 8 + (s.charAt(++i) - '0');
                            count++;
                        }
                        bos.write(val & 0xFF);
                    } else {
                        bos.write(n & 0xFF);
                    }
            }
        }
        return bos.toByteArray();
    }
}
