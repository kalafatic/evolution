package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.impl.service.LanguageDetector;
import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Phase 3 representative multilingual validation corpus. Reports accuracy, per-language
 * confusion matrix, UNKNOWN rate and mixed-language detection quality for the deterministic
 * language detector. Script detection remains a separate output field.
 */
public class MultilingualCorpusValidationTest {

    private static final class Doc {
        final String expected;
        final String text;
        Doc(String expected, String text) { this.expected = expected; this.text = text; }
    }

    private static List<Doc> clearDocs() {
        List<Doc> docs = new ArrayList<>();
        // English
        docs.add(new Doc("en", "The development team reviewed the architecture and decided that the new pipeline should be tested with the existing tools before it is deployed to the production environment."));
        docs.add(new Doc("en", "This document explains how the system stores the dataset on disk and why it does not keep all of the records in memory during preparation."));
        docs.add(new Doc("en", "When the application starts, it opens the configuration file and reads the values that are needed for the current session."));
        // German
        docs.add(new Doc("de", "Das Entwicklungsteam hat die Architektur geprüft und entschieden, dass die neue Pipeline mit den vorhandenen Werkzeugen getestet werden soll, bevor sie in die Produktion kommt."));
        docs.add(new Doc("de", "Dieses Dokument erklärt, wie das System den Datensatz auf der Festplatte speichert und warum es nicht alle Datensätze während der Verarbeitung im Speicher hält."));
        docs.add(new Doc("de", "Wenn die Anwendung gestartet wird, öffnet sie die Konfigurationsdatei und liest die Werte, die für die aktuelle Sitzung benötigt werden."));
        // French
        docs.add(new Doc("fr", "L'équipe de développement a examiné l'architecture et a décidé que le nouveau pipeline doit être testé avec les outils existants avant d'être déployé dans l'environnement de production."));
        docs.add(new Doc("fr", "Ce document explique comment le système stocke l'ensemble de données sur le disque et pourquoi il ne conserve pas tous les enregistrements en mémoire pendant la préparation."));
        docs.add(new Doc("fr", "Lorsque l'application démarre, elle ouvre le fichier de configuration et lit les valeurs qui sont nécessaires pour la session en cours."));
        // Spanish
        docs.add(new Doc("es", "El equipo de desarrollo revisó la arquitectura y decidió que el nuevo proceso debe probarse con las herramientas existentes antes de implementarlo en el entorno de producción."));
        docs.add(new Doc("es", "Este documento explica cómo el sistema almacena el conjunto de datos en el disco y por qué no mantiene todos los registros en la memoria durante la preparación."));
        docs.add(new Doc("es", "Cuando la aplicación se inicia, abre el archivo de configuración y lee los valores que son necesarios para la sesión actual."));
        // Czech
        docs.add(new Doc("cs", "Vývojový tým zkontroloval architekturu a rozhodl, že nová pipeline musí být otestována s existujícími nástroji, než bude nasazena do produkčního prostředí."));
        docs.add(new Doc("cs", "Tento dokument vysvětluje, jak systém ukládá datovou sadu na disk a proč nedrží všechny záznamy v paměti během přípravy."));
        docs.add(new Doc("cs", "Když se aplikace spustí, otevře konfigurační soubor a přečte hodnoty, které jsou potřeba pro aktuální relaci."));
        // Slovak
        docs.add(new Doc("sk", "Vývojový tím skontroloval architektúru a rozhodol, že nový proces musí byť otestovaný s existujúcimi nástrojmi, kým bude nasadený do produkčného prostredia."));
        docs.add(new Doc("sk", "Tento dokument vysvetľuje, ako systém ukladá dátovú sadu na disk a prečo nedrží všetky záznamy v pamäti počas prípravy."));
        docs.add(new Doc("sk", "Keď sa aplikácia spustí, otvorí konfiguračný súbor a prečíta hodnoty, ktoré sú potrebné pre aktuálnu reláciu."));
        // Polish
        docs.add(new Doc("pl", "Zespół programistów sprawdził architekturę i zdecydował, że nowy proces powinien zostać przetestowany przy użyciu istniejących narzędzi, zanim zostanie wdrożony do środowiska produkcyjnego."));
        docs.add(new Doc("pl", "Ten dokument wyjaśnia, w jaki sposób system przechowuje zbiór danych na dysku i dlaczego nie trzyma wszystkich rekordów w pamięci podczas przetwarzania."));
        docs.add(new Doc("pl", "Gdy aplikacja się uruchamia, otwiera plik konfiguracyjny i odczytuje wartości, które są potrzebne dla bieżącej sesji."));
        // Russian
        docs.add(new Doc("ru", "Команда разработчиков проверила архитектуру и решила, что новый процесс должен быть протестирован с существующими инструментами, прежде чем он будет развернут в рабочей среде."));
        docs.add(new Doc("ru", "Этот документ объясняет, как система хранит набор данных на диске и почему она не держит все записи в памяти во время обработки."));
        docs.add(new Doc("ru", "Когда приложение запускается, оно открывает файл конфигурации и читает значения, которые нужны для текущей сессии."));
        // Ukrainian
        docs.add(new Doc("uk", "Команда розробників перевірила архітектуру і вирішила, що новий процес має бути перевірений з наявними інструментами, перш ніж його буде розгорнуто у виробничому середовищі."));
        docs.add(new Doc("uk", "Цей документ пояснює, як система зберігає набір даних на диску і чому вона не тримає всі записи в пам'яті під час обробки."));
        docs.add(new Doc("uk", "Коли застосунок запускається, він відкриває файл конфігурації та читає значення, які потрібні для поточної сесії."));
        // Arabic
        docs.add(new Doc("ar", "قام فريق التطوير بمراجعة البنية المعمارية وقرر أن العملية الجديدة يجب أن تختبر بالأدوات الموجودة قبل نشرها في بيئة الإنتاج."));
        docs.add(new Doc("ar", "يشرح هذا المستند كيف يخزن النظام مجموعة البيانات على القرص ولماذا لا يحتفظ بجميع السجلات في الذاكرة أثناء المعالجة."));
        // Chinese
        docs.add(new Doc("zh", "开发团队审查了系统架构，并决定在部署到生产环境之前必须使用现有工具测试新的处理流程。"));
        docs.add(new Doc("zh", "本文档说明系统如何将数据集存储在磁盘上，以及为什么在处理过程中不把所有记录保留在内存中。"));
        // Japanese
        docs.add(new Doc("ja", "開発チームはアーキテクチャを確認し、本番環境に展開する前に既存のツールで新しい処理をテストする必要があると判断しました。"));
        docs.add(new Doc("ja", "このドキュメントでは、システムがデータセットをディスクに保存する方法と、処理中にすべてのレコードをメモリに保持しない理由を説明します。"));
        // Korean
        docs.add(new Doc("ko", "개발팀은 아키텍처를 검토하고 운영 환경에 배포하기 전에 기존 도구로 새로운 처리 과정을 테스트해야 한다고 결정했습니다."));
        docs.add(new Doc("ko", "이 문서는 시스템이 데이터 세트를 디스크에 저장하는 방법과 처리 중에 모든 레코드를 메모리에 유지하지 않는 이유를 설명합니다."));
        return docs;
    }

    @Test
    public void languageDetectionCorpusAccuracyConfusionAndMixedQuality() {
        List<Doc> clear = clearDocs();
        Map<String, Map<String, Integer>> confusion = new LinkedHashMap<>();
        int correct = 0, unknown = 0, scriptMismatches = 0;
        for (Doc d : clear) {
            LanguageDetector.Result r = LanguageDetector.detect(d.text);
            confusion.computeIfAbsent(d.expected, k -> new LinkedHashMap<>())
                    .merge(r.language, 1, Integer::sum);
            if (r.language.equals(d.expected)) correct++;
            if (LanguageDetector.UNKNOWN.equals(r.language)) unknown++;
            boolean expectedCyr = d.expected.equals("ru") || d.expected.equals("uk");
            if (expectedCyr && !"cyrillic".equals(r.script)) scriptMismatches++;
            if (d.expected.equals("ar") && !"arabic".equals(r.script)) scriptMismatches++;
            if ((d.expected.equals("zh") || d.expected.equals("ja")) && !("han".equals(r.script) || "kana".equals(r.script))) scriptMismatches++;
            if (d.expected.equals("ko") && !"hangul".equals(r.script)) scriptMismatches++;
        }
        double accuracy = (double) correct / clear.size();
        double unknownRate = (double) unknown / clear.size();
        StringBuilder cm = new StringBuilder();
        for (Map.Entry<String, Map<String, Integer>> e : confusion.entrySet()) {
            cm.append("\n  ").append(e.getKey()).append(" -> ").append(e.getValue());
        }
        System.out.printf(Locale.ROOT,
                "[LANGUAGE-AUDIT] clearDocs=%d correct=%d accuracy=%.4f unknown=%d unknownRate=%.4f scriptMismatches=%d%n  confusion=%s%n",
                clear.size(), correct, accuracy, unknown, unknownRate, scriptMismatches, cm);

        // Representative clear documents must be labeled; allow a small heuristic error margin.
        assertTrue("clear-document accuracy too low: " + accuracy, accuracy >= 0.90);
        assertEquals("unique script detection mismatches", 0, scriptMismatches);
        for (String lang : List.of("en", "de", "fr", "es", "cs", "sk", "pl", "ru", "uk", "ar", "zh", "ja", "ko")) {
            int hits = confusion.getOrDefault(lang, Map.of()).getOrDefault(lang, 0);
            assertTrue("language " + lang + " must be detected on clear corpus docs (hits=" + hits + ")", hits >= 2);
        }

        // Mixed-language documents: balanced two-language text must be flagged mixed with alternatives.
        List<String> mixedDocs = List.of(
                "The development team reviewed the architecture and decided that the pipeline must be tested before deployment. Das Entwicklungsteam hat die Architektur geprüft und entschieden, dass die Pipeline vor dem Einsatz getestet werden muss.",
                "Le système stocke les données sur le disque et ne conserve pas tous les enregistrements en mémoire. El sistema almacena los datos en el disco y no mantiene todos los registros en la memoria.",
                "Команда розробників перевірила архітектуру і вирішила, що процес потрібно перевірити перед розгортанням. Команда разработчиков проверила архитектуру и решила, что процесс нужно проверить перед развертыванием.");
        int mixedDetected = 0;
        for (String m : mixedDocs) {
            LanguageDetector.Result r = LanguageDetector.detect(m);
            if (r.mixed && !r.alternatives.isEmpty()) mixedDetected++;
        }
        double mixedRecall = (double) mixedDetected / mixedDocs.size();
        System.out.printf(Locale.ROOT, "[LANGUAGE-AUDIT] mixedDocs=%d mixedDetected=%d mixedRecall=%.4f%n",
                mixedDocs.size(), mixedDetected, mixedRecall);
        assertTrue("mixed-language detection recall too low: " + mixedRecall, mixedRecall >= 0.66);

        // Very short / low-signal / technical-without-function-words must not force a guess.
        List<String> lowSignal = List.of(
                "Hi there",
                "xqzv plumb flurb zzz",
                "HTTP JSON API endpoint returns 404 error code",
                "UTF-8 4096 8192 16384",
                "OK");
        int unknownLow = 0;
        for (String t : lowSignal) {
            LanguageDetector.Result r = LanguageDetector.detect(t);
            if (LanguageDetector.UNKNOWN.equals(r.language)) unknownLow++;
        }
        double lowSignalUnknownRate = (double) unknownLow / lowSignal.size();
        System.out.printf(Locale.ROOT, "[LANGUAGE-AUDIT] lowSignalDocs=%d unknown=%d unknownRate=%.4f%n",
                lowSignal.size(), unknownLow, lowSignalUnknownRate);
        assertTrue("low-signal texts must remain UNKNOWN rather than forced: rate=" + lowSignalUnknownRate,
                lowSignalUnknownRate >= 0.80);
    }
}
