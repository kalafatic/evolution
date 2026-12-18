package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.service.ContentClassifier;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import eu.kalafatic.evolution.forge.data.impl.service.LanguageDetector;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 4 independent multilingual/content-classification validation with a larger corpus,
 * precision/recall/confusion metrics, UNKNOWN/mixed/calibration checks and metadata-driven
 * content classification. Also verifies preparation accounts for every input record.
 */
public class MultilingualAndContentPhase4Test {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class Doc {
        final String expected;
        final String text;
        final int variant;
        Doc(String expected, String text, int variant) { this.expected = expected; this.text = text; this.variant = variant; }
    }

    private static List<Doc> clearCorpus() {
        Map<String, String[]> templates = new LinkedHashMap<>();
        templates.put("en", new String[]{
                "The development team reviewed the architecture and decided that the new pipeline should be tested with the existing tools before deployment to production.",
                "This document explains how the system stores the dataset on disk and why it does not keep all records in memory during preparation.",
                "When the application starts, it opens the configuration file and reads the values that are needed for the current session.",
                "Engineers verify the behavior with automated tests and clear diagnostics for each component in the workflow.",
                "The report describes the quality metrics and confirms that every source record is accounted for without silent loss.",
                "Our service processes the input stream and writes a canonical artifact with checksums and provenance metadata."});
        templates.put("de", new String[]{
                "Das Entwicklungsteam hat die Architektur geprüft und entschieden, dass die neue Pipeline mit den vorhandenen Werkzeugen getestet werden soll, bevor sie in Produktion geht.",
                "Dieses Dokument erklärt, wie das System den Datensatz auf der Festplatte speichert und warum es nicht alle Datensätze im Speicher hält.",
                "Wenn die Anwendung gestartet wird, öffnet sie die Konfigurationsdatei und liest die Werte für die aktuelle Sitzung.",
                "Die Entwickler prüfen das Verhalten mit automatischen Tests und klaren Diagnosen für jede Komponente.",
                "Der Bericht beschreibt die Qualitätsmetriken und bestätigt, dass jeder Datensatz berücksichtigt wird.",
                "Unser Dienst verarbeitet die Eingabe und schreibt ein kanonisches Archiv mit Prüfsummen und Herkunftsinformationen."});
        templates.put("fr", new String[]{
                "L'équipe de développement a examiné l'architecture et a décidé que le nouveau pipeline doit être testé avec les outils existants avant le déploiement.",
                "Ce document explique comment le système stocke l'ensemble de données sur le disque et pourquoi il ne conserve pas tous les enregistrements en mémoire.",
                "Lorsque l'application démarre, elle ouvre le fichier de configuration et lit les valeurs nécessaires pour la session en cours.",
                "Les ingénieurs vérifient le comportement avec des tests automatisés et des diagnostics clairs pour chaque composant.",
                "Le rapport décrit les métriques de qualité et confirme que chaque enregistrement est pris en compte sans perte silencieuse.",
                "Notre service traite le flux d'entrée et écrit une archive canonique avec des sommes de contrôle et des métadonnées."});
        templates.put("es", new String[]{
                "El equipo de desarrollo revisó la arquitectura y decidió que el nuevo proceso debe probarse con las herramientas existentes antes de la implementación.",
                "Este documento explica cómo el sistema almacena el conjunto de datos en el disco y por qué no mantiene todos los registros en memoria.",
                "Cuando la aplicación se inicia, abre el archivo de configuración y lee los valores necesarios para la sesión actual.",
                "Los ingenieros verifican el comportamiento con pruebas automatizadas y diagnósticos claros para cada componente.",
                "El informe describe las métricas de calidad y confirma que cada registro se contabiliza sin pérdida silenciosa.",
                "Nuestro servicio procesa el flujo de entrada y escribe un archivo canónico con sumas de verificación y metadatos."});
        templates.put("cs", new String[]{
                "Vývojový tým zkontroloval architekturu a rozhodl, že nová pipeline musí být otestována s existujícími nástroji před nasazením do produkce.",
                "Tento dokument vysvětluje, jak systém ukládá datovou sadu na disk a proč nedrží všechny záznamy v paměti během přípravy.",
                "Když se aplikace spustí, otevře konfigurační soubor a přečte hodnoty, které jsou potřeba pro aktuální relaci.",
                "Vývojáři ověřují chování pomocí automatických testů a jasné diagnostiky pro každou komponentu.",
                "Zpráva popisuje metriky kvality a potvrzuje, že každý záznam je započítán bez tichého ztrácení.",
                "Naše služba zpracuje vstupní proud a zapíše kanonický archiv s kontrolními součty a metadaty."});
        templates.put("sk", new String[]{
                "Vývojový tím skontroloval architektúru a rozhodol, že nový proces musí byť otestovaný s existujúcimi nástrojmi pred nasadením do produkcie.",
                "Tento dokument vysvetľuje, ako systém ukladá dátovú sadu na disk a prečo nedrží všetky záznamy v pamäti počas prípravy.",
                "Keď sa aplikácia spustí, otvorí konfiguračný súbor a prečíta hodnoty, ktoré sú potrebné pre aktuálnu reláciu.",
                "Vývojári overujú správanie pomocou automatických testov a jasnej diagnostiky pre každú komponentu.",
                "Správa popisuje metriky kvality a potvrdzuje, že každý záznam je započítaný bez tichého strácania.",
                "Naša služba spracuje vstupný prúd a zapíše kanonický archív s kontrolnými súčtami a metadátami."});
        templates.put("pl", new String[]{
                "Zespół programistów sprawdził architekturę i zdecydował, że nowy proces powinien zostać przetestowany z istniejącymi narzędziami przed wdrożeniem do produkcji.",
                "Ten dokument wyjaśnia, w jaki sposób system przechowuje zbiór danych na dysku i dlaczego nie trzyma wszystkich rekordów w pamięci podczas przetwarzania.",
                "Gdy aplikacja się uruchamia, otwiera plik konfiguracyjny i odczytuje wartości, które są potrzebne dla bieżącej sesji.",
                "Inżynierowie weryfikują zachowanie za pomocą automatycznych testów oraz jasnej diagnostyki dla każdego komponentu.",
                "Raport opisuje metryki jakości i potwierdza, że każdy rekord jest uwzględniony bez cichej utraty danych.",
                "Nasz serwis przetwarza strumień wejściowy i zapisuje kanoniczne archiwum z sumami kontrolnymi oraz metadanymi."});
        templates.put("ru", new String[]{
                "Команда разработчиков проверила архитектуру и решила, что новый процесс должен быть протестирован с существующими инструментами перед развертыванием в рабочей среде.",
                "Этот документ объясняет, как система хранит набор данных на диске и почему она не держит все записи в памяти во время обработки.",
                "Когда приложение запускается, оно открывает файл конфигурации и читает значения, которые нужны для текущей сессии.",
                "Инженеры проверяют поведение с помощью автоматических тестов и понятной диагностики для каждого компонента.",
                "Отчет описывает метрики качества и подтверждает, что каждая запись учитывается без тихой потери данных.",
                "Наш сервис обрабатывает входной поток и записывает канонический архив с контрольными суммами и метаданными."});
        templates.put("uk", new String[]{
                "Команда розробників перевірила архітектуру і вирішила, що новий процес має бути перевірений з наявними інструментами перед розгортанням у виробничому середовищі.",
                "Цей документ пояснює, як система зберігає набір даних на диску і чому вона не тримає всі записи в пам'яті під час обробки.",
                "Коли застосунок запускається, він відкриває файл конфігурації та читає значення, які потрібні для поточної сесії.",
                "Інженери перевіряють поведінку за допомогою автоматичних тестів і чіткої діагностики для кожного компонента.",
                "Звіт описує метрики якості та підтверджує, що кожен запис враховано без тихої втрати даних.",
                "Наш сервіс обробляє вхідний потік і записує канонічний архів з контрольними сумами та метаданими."});
        templates.put("ar", new String[]{
                "قام فريق التطوير بمراجعة البنية المعمارية وقرر أن العملية الجديدة يجب أن تختبر بالأدوات الموجودة قبل نشرها في بيئة الإنتاج.",
                "يشرح هذا المستند كيف يخزن النظام مجموعة البيانات على القرص ولماذا لا يحتفظ بجميع السجلات في الذاكرة أثناء المعالجة.",
                "عند تشغيل التطبيق يفتح ملف الإعدادات ويقرأ القيم المطلوبة للجلسة الحالية.",
                "يتحقق المهندسون من السلوك باستخدام الاختبارات الآلية والتشخيص الواضح لكل مكون.",
                "يصف التقرير مقاييس الجودة ويؤكد أن كل سجل محسوب دون فقدان صامت للبيانات.",
                "تقوم خدمتنا بمعالجة تيار الإدخال وتكتب أرشيفا قياسيا مع مجموعات التحقق والبيانات الوصفية."});
        templates.put("zh", new String[]{
                "开发团队审查了系统架构，并决定在部署到生产环境之前必须使用现有工具测试新的处理流程。",
                "本文档说明系统如何将数据集存储在磁盘上，以及为什么在处理过程中不把所有记录保留在内存中。",
                "当应用程序启动时，它会打开配置文件并读取当前会话所需的值。",
                "工程师使用自动化测试和清晰的诊断信息验证每个组件的行为。",
                "报告描述了质量指标并确认每条记录都被计算在内，没有静默丢失数据。",
                "我们的服务处理输入流并写入带有校验和来源信息的规范归档文件。"});
        templates.put("ja", new String[]{
                "開発チームはアーキテクチャを確認し、本番環境に展開する前に既存のツールで新しい処理をテストする必要があると判断しました。",
                "このドキュメントでは、システムがデータセットをディスクに保存する方法と、処理中にすべてのレコードをメモリに保持しない理由を説明します。",
                "アプリケーションが起動すると設定ファイルを開き、現在のセッションに必要な値を読み込みます。",
                "エンジニアは自動テストと明確な診断情報を使用して各コンポーネントの動作を検証します。",
                "レポートは品質指標を説明し、すべてのレコードが静かなデータ損失なしに処理されることを確認します。",
                "サービスは入力ストリームを処理し、チェックサムと来歴情報を含む標準アーカイブを書き込みます。"});
        templates.put("ko", new String[]{
                "개발팀은 아키텍처를 검토하고 운영 환경에 배포하기 전에 기존 도구로 새로운 처리 과정을 테스트해야 한다고 결정했습니다.",
                "이 문서는 시스템이 데이터 세트를 디스크에 저장하는 방법과 처리 중에 모든 레코드를 메모리에 유지하지 않는 이유를 설명합니다.",
                "응용 프로그램이 시작되면 구성 파일을 열고 현재 세션에 필요한 값을 읽습니다.",
                "엔지니어는 자동화된 테스트와 명확한 진단 정보로 각 구성 요소의 동작을 검증합니다.",
                "보고서는 품질 지표를 설명하고 모든 레코드가 조용한 데이터 손실 없이 계산됨을 확인합니다.",
                "서비스는 입력 스트림을 처리하고 체크섬과 출처 정보가 포함된 정규 아카이브를 작성합니다."});
        List<Doc> docs = new ArrayList<>();
        for (Map.Entry<String, String[]> e : templates.entrySet()) {
            for (int variant = 0; variant < 8; variant++) {
                String[] t = e.getValue();
                String base = t[variant % t.length] + " " + t[(variant + 1) % t.length];
                // Unique identifier keeps documents independent while preserving language evidence.
                String text = base + " [" + e.getKey() + "-" + variant + "-" + Long.toHexString(991L * (variant + 3) + e.getKey().hashCode()) + "]";
                docs.add(new Doc(e.getKey(), text, variant));
            }
        }
        return docs;
    }

    @Test
    public void largerMultilingualCorpusMetricsCalibrationAndContentClasses() {
        List<Doc> docs = clearCorpus();
        Map<String, Map<String, Integer>> confusion = new LinkedHashMap<>();
        Map<String, int[]> counts = new LinkedHashMap<>(); // TP FP FN
        int correct = 0, unknown = 0;
        Map<String, int[]> confidenceBuckets = new LinkedHashMap<>(); // total, correct
        for (Doc d : docs) {
            LanguageDetector.Result r = LanguageDetector.detect(d.text);
            confusion.computeIfAbsent(d.expected, k -> new LinkedHashMap<>())
                    .merge(r.language, 1, Integer::sum);
            boolean ok = r.language.equals(d.expected);
            if (!ok) {
                System.out.printf(Locale.ROOT, "[LANGUAGE-PHASE4][MISMATCH] expected=%s actual=%s text=%s%n",
                        d.expected, r.language, d.text);
            }
            if (ok) correct++;
            if (LanguageDetector.UNKNOWN.equals(r.language)) unknown++;
            int[] c = counts.computeIfAbsent(d.expected, k -> new int[3]);
            if (ok) c[0]++; else { c[1]++; } // tp / false negatives (for expected class)
            if (!ok && !LanguageDetector.UNKNOWN.equals(r.language)) {
                counts.computeIfAbsent(r.language, k -> new int[3])[2]++; // false positives for predicted class
            }
            String bucket = r.confidence >= 0.80 ? "high>=0.80" : r.confidence >= 0.50 ? "medium0.50-0.80" : "low<0.50";
            int[] b = confidenceBuckets.computeIfAbsent(bucket, k -> new int[2]);
            b[0]++; if (ok) b[1]++;
        }
        double accuracy = (double) correct / docs.size();
        double unknownRate = (double) unknown / docs.size();
        StringBuilder cm = new StringBuilder();
        for (Map.Entry<String, Map<String, Integer>> e : confusion.entrySet()) {
            cm.append("\n  ").append(e.getKey()).append(" -> ").append(e.getValue());
        }
        StringBuilder perLang = new StringBuilder();
        for (Map.Entry<String, int[]> e : counts.entrySet()) {
            int tp = e.getValue()[0], fp = e.getValue()[2], fn = e.getValue()[1];
            double precision = (tp + fp) == 0 ? 1.0 : (double) tp / (tp + fp);
            double recall = (tp + fn) == 0 ? 0.0 : (double) tp / (tp + fn);
            perLang.append(String.format(Locale.ROOT, " %s(P=%.3f,R=%.3f)", e.getKey(), precision, recall));
            assertTrue("precision for " + e.getKey() + " too low: " + precision, precision >= 0.85);
            assertTrue("recall for " + e.getKey() + " too low: " + recall, recall >= 0.85);
        }
        System.out.printf(Locale.ROOT,
                "[LANGUAGE-PHASE4] docs=%d correct=%d accuracy=%.4f unknown=%d unknownRate=%.4f%n  perLanguage:%s%n  confusion=%s%n  calibration=%s%n",
                docs.size(), correct, accuracy, unknown, unknownRate, perLang, cm, confidenceBuckets);
        assertTrue("accuracy too low: " + accuracy, accuracy >= 0.95);
        assertEquals("clear multilingual corpus must not be UNKNOWN", 0, unknown);
        for (String lang : List.of("en", "de", "fr", "es", "cs", "sk", "pl", "ru", "uk", "ar", "zh", "ja", "ko")) {
            assertTrue("language missing from corpus metrics: " + lang, counts.containsKey(lang));
        }
        assertTrue("high confidence bucket must be accurate", confidenceBuckets.containsKey("high>=0.80"));
        int[] high = confidenceBuckets.get("high>=0.80");
        assertTrue("high confidence calibration", high[1] * 10 >= high[0] * 9);

        // Mixed-language detection over a larger set.
        List<String> mixed = List.of(
                "The development team reviewed the architecture and decided that the pipeline must be tested before deployment. Das Entwicklungsteam hat die Architektur geprüft und entschieden, dass die Pipeline vor dem Einsatz getestet werden muss.",
                "Le système stocke les données sur le disque et ne conserve pas tous les enregistrements en mémoire. El sistema almacena los datos en el disco y no mantiene todos los registros en la memoria.",
                "Команда розробників перевірила архітектуру і вирішила, що процес потрібно перевірити перед розгортанням. Команда разработчиков проверила архитектуру и решила, что процесс нужно проверить перед развертыванием.",
                "This report describes quality metrics without silent loss. Ce rapport décrit les métriques de qualité sans perte silencieuse.",
                "Die Entwickler prüfen das Verhalten mit automatischen Tests. The engineers verify behavior with automated tests.");
        int mixedDetected = 0;
        for (String m : mixed) {
            LanguageDetector.Result r = LanguageDetector.detect(m);
            if (r.mixed && !r.alternatives.isEmpty()) mixedDetected++;
        }
        // Binary mixed-vs-single confusion using the clear corpus as non-mixed negatives.
        int mixedTrueNegatives = 0;
        int mixedFalsePositives = 0;
        for (Doc d : docs) {
            LanguageDetector.Result r = LanguageDetector.detect(d.text);
            if (r.mixed) mixedFalsePositives++;
            else mixedTrueNegatives++;
        }
        int mixedFalseNegatives = mixed.size() - mixedDetected;
        double mixedPrecision = (mixedDetected + mixedFalsePositives) == 0 ? 1.0
                : (double) mixedDetected / (mixedDetected + mixedFalsePositives);
        double mixedRecall = (double) mixedDetected / mixed.size();
        double mixedF1 = mixedPrecision + mixedRecall == 0 ? 0.0
                : 2 * mixedPrecision * mixedRecall / (mixedPrecision + mixedRecall);
        System.out.printf(Locale.ROOT,
                "[LANGUAGE-PHASE4] mixedMetrics={\"TP\":%d,\"FP\":%d,\"FN\":%d,\"TN\":%d,"
                        + "\"precision\":%.3f,\"recall\":%.3f,\"f1\":%.3f}%n",
                mixedDetected, mixedFalsePositives, mixedFalseNegatives, mixedTrueNegatives,
                mixedPrecision, mixedRecall, mixedF1);
        assertTrue("mixed recall too low", mixedDetected >= 3);
        assertTrue("mixed precision too low: " + mixedPrecision, mixedPrecision >= 0.70);

        // Short / low-signal remain UNKNOWN.
        List<String> lowSignal = List.of("Hi there", "xqzv plumb flurb", "HTTP JSON API endpoint",
                "UTF-8 4096 8192", "OK", "12345", "---", "a");
        int unknownLow = 0;
        for (String t : lowSignal) {
            if (LanguageDetector.UNKNOWN.equals(LanguageDetector.detect(t).language)) unknownLow++;
        }
        assertTrue("low signal must remain UNKNOWN: " + unknownLow + "/" + lowSignal.size(),
                unknownLow >= 7);

        // Metadata-driven content classification.
        NormalizedSample prose = NormalizedSample.createTextSample(
                "The system preserves the complete document with careful memory management and clear diagnostics for every record processed.", "p");
        prose.getMetadata().put("sourceFormat", "text");
        assertEquals(ContentClassifier.NATURAL_LANGUAGE_PROSE, ContentClassifier.classify(prose).contentClass);

        NormalizedSample code = NormalizedSample.createTextSample(
                "public class Example {\n  public static void main(String[] args) {\n    return;\n  }\n}", "code.java");
        code.getMetadata().put("sourceFormat", "java");
        assertEquals(ContentClassifier.SOURCE_CODE, ContentClassifier.classify(code).contentClass);

        NormalizedSample yaml = NormalizedSample.createTextSample("name: value\nmode: production\n", "config.yaml");
        yaml.getMetadata().put("sourceFormat", "yaml");
        assertEquals(ContentClassifier.CONFIGURATION, ContentClassifier.classify(yaml).contentClass);

        NormalizedSample csv = NormalizedSample.createTextSample("id,name,value\n1,alpha,42\n", "table.csv");
        csv.getMetadata().put("sourceFormat", "csv");
        assertEquals(ContentClassifier.STRUCTURED_TABLE, ContentClassifier.classify(csv).contentClass);

        NormalizedSample technical = NormalizedSample.createTextSample(
                "## API\nUse the endpoint parameter configuration for the function and documentation reference.", "doc.md");
        technical.getMetadata().put("sourceFormat", "markdown");
        assertEquals(ContentClassifier.TECHNICAL_DOCUMENTATION, ContentClassifier.classify(technical).contentClass);
    }

    @Test
    public void preparationAccountsForAllMultilingualAndCodeRecordsWithoutSilentDrop() throws Exception {
        List<Doc> docs = clearCorpus();
        File srcDir = tempFolder.newFolder("multilingual_p4_src");
        int expectedRecords = 0;
        for (Doc d : docs) {
            File f = new File(srcDir, d.expected + "_" + d.variant + ".txt");
            Files.writeString(f.toPath(), d.text, StandardCharsets.UTF_8);
            expectedRecords++;
        }
        for (int i = 0; i < 8; i++) {
            File code = new File(srcDir, "Example" + i + ".java");
            Files.writeString(code.toPath(),
                    "public class Example" + i + " {\n"
                            + "  // unique code sample " + i + " " + Long.toHexString(i * 131L + 7) + "\n"
                            + "  public static int compute" + i + "(int x) { return x * " + (i + 3) + " + " + i + "; }\n}\n",
                    StandardCharsets.UTF_8);
            expectedRecords++;
        }
        File outDir = tempFolder.newFolder("multilingual_p4_out");
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, srcDir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        assertTrue("all source records must be explicitly accounted for",
                result.getRecordsRead() == expectedRecords);
        long accepted = result.getRecordsAccepted();
        long rejected = result.getRecordsRejected();
        long duplicates = result.getDuplicateCount();
        assertEquals("accepted + rejected + duplicates must equal records read",
                expectedRecords, accepted + rejected + duplicates);
        assertTrue("most multilingual records should be accepted (got " + accepted + ")",
                accepted >= docs.size() - 5);

        EvoDatasetArtifact meta = EvoDatasetArtifact.loadMetadataOnly(new File(result.getOutputPath()));
        JSONObject diagnostics = meta.getPreparationDiagnostics();
        JSONObject contentDist = diagnostics.optJSONObject("contentDistribution");
        assertNotNull(contentDist);
        assertTrue("code content class must be recorded",
                contentDist.has(ContentClassifier.SOURCE_CODE));
        assertTrue("language distribution must contain multiple languages",
                diagnostics.optJSONObject("languageDistribution").length() >= 8);
        JSONObject qualification = meta.getQualificationReport();
        assertNotNull(qualification);
        assertTrue(qualification.has("contentDistribution"));
        assertTrue(qualification.has("languageDistribution"));
        assertTrue(qualification.optLong("acceptedRecords") == accepted);
    }
}
