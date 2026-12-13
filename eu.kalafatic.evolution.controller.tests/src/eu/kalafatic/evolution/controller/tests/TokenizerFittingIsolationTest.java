package eu.kalafatic.evolution.controller.tests;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression test for the tokenizer/screening leakage defect.
 *
 * <p>The production engine used to build its tokenizer-training sample and its candidate
 * screening subset from {@code data.jsonl} <b>and</b> {@code val_data.jsonl}. Validation text
 * must never influence tokenizer fitting or candidate selection. The engine now samples the
 * training entry only; this test locks the data-layer contract that makes that correct:</p>
 *
 * <ul>
 *   <li>a train-only source never returns validation documents;</li>
 *   <li>a source that lists both entries does (which is exactly why the engine must not).</li>
 * </ul>
 */
public class TokenizerFittingIsolationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private File archive() throws Exception {
        StringBuilder train = new StringBuilder();
        StringBuilder val = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            train.append("{\"id\":\"train-").append(i)
                    .append("\",\"type\":\"TEXT\",\"text\":\"TRAINONLY story about a small train and a red ball. ")
                    .append("It went down the hill and stopped by the river.\"}\n");
            val.append("{\"id\":\"val-").append(i)
                    .append("\",\"type\":\"TEXT\",\"text\":\"VALONLY paragraph about a quiet valley and a blue bird. ")
                    .append("The bird sang near the old tree.\"}\n");
        }
        File f = new File(tempFolder.getRoot(), "leakage.evodata");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(f))) {
            zos.putNextEntry(new ZipEntry("data.jsonl"));
            zos.write(train.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("val_data.jsonl"));
            zos.write(val.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return f;
    }

    @Test
    public void trainingOnlySourceNeverSamplesValidationDocuments() throws Exception {
        File f = archive();
        StreamingNormalizedData trainOnly = new StreamingNormalizedData(f, "data.jsonl");
        StreamingNormalizedData.TextSample sample = trainOnly.sampleTextBounded(100_000);

        assertTrue("train records must be sampled", sample.totalRecords == 30);
        assertTrue("training text must contain TRAINONLY content", sample.text.contains("TRAINONLY"));
        assertFalse("tokenizer/screening sampling must never include validation text",
                sample.text.contains("VALONLY"));
    }

    @Test
    public void listingBothEntriesWouldIncludeValidationText() throws Exception {
        // Documents WHY the engine must pass only data.jsonl: a both-entry source mixes
        // validation text into the sample.
        File f = archive();
        StreamingNormalizedData both = new StreamingNormalizedData(f, "data.jsonl", "val_data.jsonl");
        StreamingNormalizedData.TextSample sample = both.sampleTextBounded(100_000);
        assertTrue("both-entry sampling includes training text", sample.text.contains("TRAINONLY"));
        assertTrue("both-entry sampling includes validation text", sample.text.contains("VALONLY"));
    }
}
