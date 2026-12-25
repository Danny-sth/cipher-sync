package com.vaultsync.mcp;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NoteSearchTest {

    private final Map<String, String> vault = new TreeMap<>();

    private List<String> find(String query) {
        return NoteSearch.search(query, List.copyOf(vault.keySet()), vault::get).hits().stream()
                .flatMap(hit -> hit.lines().isEmpty() ? java.util.stream.Stream.of(hit.path())
                        : hit.lines().stream().map(line -> hit.path() + ":" + line.number() + ": " + line.text()))
                .toList();
    }

    @Test
    void findsOnlyNotesThatHoldEveryWord() {
        vault.put("Both.md", "# Мост\nключ подключения");
        vault.put("One.md", "ключ от квартиры");

        assertThat(find("ключ мост")).containsExactly("Both.md:1: # Мост", "Both.md:2: ключ подключения");
        assertThat(find("ключ гараж")).isEmpty();
    }

    @Test
    void findsAWordInAnyForm() {
        vault.put("Ru.md", "Переехал с заметками на новые серверы, ещё один ёж");
        vault.put("En.md", "Moved the backups to São Paulo");

        assertThat(find("заметка сервер")).hasSize(1);
        assertThat(find("Еще ежи")).hasSize(1);
        assertThat(find("backup sao paulo")).hasSize(1);
    }

    @Test
    void ranksTheNameAndTheDensityOfWordsFirst() {
        vault.put("A.md", "в этой длинной заметке про разное один раз названа биржа " + "и ещё слова ".repeat(200));
        vault.put("Биржа.md", "курсы");
        vault.put("C.md", "биржа, биржа и биржа");

        assertThat(NoteSearch.search("биржа", List.copyOf(vault.keySet()), vault::get).hits())
                .extracting(NoteSearch.Hit::path).containsExactly("Биржа.md", "C.md", "A.md");
    }

    @Test
    void findsVersionsDatesIdentifiersAndShortWords() {
        vault.put("Log.md", "released 3.7.4 on 10.10.2026, commit b92a790, trader_rules_revise");
        vault.put("Ф7.md", "проект БФ, до и после");

        for (String query : List.of("3.7.4", "10.10.2026", "b92a790", "trader_rules_revise")) assertThat(find(query)).as(query).hasSize(1);
        assertThat(find("бф")).hasSize(1);
        assertThat(find("| Ф7 |")).containsExactly("Ф7.md");
        assertThat(find("до")).hasSize(1);
        assertThat(find("3.7.5")).isEmpty();
    }

    @Test
    void takesAPhraseInQuotesAsAPhrase() {
        vault.put("Near.md", "the backup server is new");
        vault.put("Far.md", "the server has no other use, and there is a backup elsewhere in this long line");

        assertThat(find("\"backup server\"")).containsExactly("Near.md:1: the backup server is new");
        assertThat(find("backup server")).hasSize(2);
    }

    @Test
    void showsTheBestLinesAndCutsLongOnesAroundTheWord() {
        vault.put("Long.md", "start\n" + "слово ".repeat(100) + "маяк " + "слово ".repeat(100));

        String line = find("маяк").getFirst();
        assertThat(line).startsWith("Long.md:2: …").endsWith("…").contains("маяк");
        assertThat(line.length()).isLessThan(270);
    }

    @Test
    void tellsHowManyNotesItFoundBeyondTheOnesItShows() {
        for (int i = 0; i < 40; i++) vault.put("N" + i + ".md", "маяк");

        NoteSearch.Result result = NoteSearch.search("маяк", List.copyOf(vault.keySet()), vault::get);
        assertThat(result.total()).isEqualTo(40);
        assertThat(result.hits()).hasSize(15);
    }

    @Test
    void refusesAQueryWithoutWordsAndTakesAnyCharacters() {
        vault.put("A.md", "text");

        assertThatThrownBy(() -> find(" ?! \"\"")).isInstanceOf(VaultException.class).hasMessageContaining("no word");
        assertThat(find("text\" AND (*:* [~")).containsExactly("A.md:1: text");
    }
}
