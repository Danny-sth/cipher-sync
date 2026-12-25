package com.vaultsync.mcp;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.CharArraySet;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.StopFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.charfilter.MappingCharFilter;
import org.apache.lucene.analysis.charfilter.NormalizeCharMap;
import org.apache.lucene.analysis.en.EnglishAnalyzer;
import org.apache.lucene.analysis.en.PorterStemFilter;
import org.apache.lucene.analysis.miscellaneous.ASCIIFoldingFilter;
import org.apache.lucene.analysis.ru.RussianAnalyzer;
import org.apache.lucene.analysis.snowball.SnowballFilter;
import org.apache.lucene.analysis.standard.StandardTokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.PhraseQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.ByteBuffersDirectory;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the notes that hold every word of a query, in any grammatical form, best first. The index
 * is built in memory for one query and dropped with it, so no readable word outlives the search.
 */
final class NoteSearch {

    private static final int MAX_NOTES = 15;
    private static final int MAX_LINES = 3;
    private static final int MAX_LINE_LENGTH = 240;
    /** A word in the name of a note says more about it than one in its text. */
    private static final float PATH_BOOST = 3;
    private static final String PATH = "path";
    private static final String PATH_WORDS = "pathWords";
    private static final String TEXT = "text";
    private static final Pattern QUOTED = Pattern.compile("\"([^\"]+)\"");

    private static final Analyzer WORDS = new WordAnalyzer(stopWords());
    /** For a query of nothing but words such as "до" or "not", which are then what is looked for. */
    private static final Analyzer ALL_WORDS = new WordAnalyzer(CharArraySet.EMPTY_SET);

    private NoteSearch() {
    }

    record Line(int number, String text) {
    }

    /** @param lines the lines that show why the note was found; empty when only its path has the words */
    record Hit(String path, List<Line> lines) {
    }

    /** @param total how many notes were found, of which {@code hits} are the best */
    record Result(long total, List<Hit> hits) {
    }

    /** @param read gives the text of a note, or null for one that is to be passed over */
    static Result search(String query, List<String> paths, UnaryOperator<String> read) {
        Analyzer analyzer = terms(WORDS, query).isEmpty() ? ALL_WORDS : WORDS;
        Set<String> words = new LinkedHashSet<>(terms(analyzer, query));
        if (words.isEmpty()) throw new VaultException("the query holds no word to look for");
        try (ByteBuffersDirectory memory = new ByteBuffersDirectory()) {
            try (IndexWriter writer = new IndexWriter(memory, new IndexWriterConfig(analyzer))) {
                for (String path : paths) {
                    String text = read.apply(path);
                    if (text == null) continue;
                    Document note = new Document();
                    note.add(new StringField(PATH, path, Field.Store.YES));
                    note.add(new TextField(PATH_WORDS, path.substring(0, path.length() - ".md".length()), Field.Store.NO));
                    note.add(new TextField(TEXT, text, Field.Store.NO));
                    writer.addDocument(note);
                }
            }
            try (DirectoryReader index = DirectoryReader.open(memory)) {
                IndexSearcher searcher = new IndexSearcher(index);
                TopDocs found = searcher.search(parse(analyzer, query), Integer.MAX_VALUE);
                List<Hit> hits = new ArrayList<>();
                for (ScoreDoc doc : found.scoreDocs) {
                    if (hits.size() == MAX_NOTES) break;
                    String path = searcher.storedFields().document(doc.doc).get(PATH);
                    String text = read.apply(path);
                    if (text != null) hits.add(new Hit(path, lines(analyzer, words, text)));
                }
                return new Result(found.totalHits.value(), hits);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Every word, and every phrase in quotes, has to be in the note: in its text or in its path. */
    private static Query parse(Analyzer analyzer, String query) {
        BooleanQuery.Builder all = new BooleanQuery.Builder();
        Matcher quoted = QUOTED.matcher(query);
        while (quoted.find()) {
            List<String> phrase = terms(analyzer, quoted.group(1));
            if (!phrase.isEmpty()) all.add(inTextOrPath(phrase), BooleanClause.Occur.MUST);
        }
        for (String word : new LinkedHashSet<>(terms(analyzer, QUOTED.matcher(query).replaceAll(" ")))) {
            all.add(inTextOrPath(List.of(word)), BooleanClause.Occur.MUST);
        }
        return all.build();
    }

    private static Query inTextOrPath(List<String> phrase) {
        String[] words = phrase.toArray(String[]::new);
        // Left-out words such as "in" keep their place in the index, so a phrase may skip over them.
        int slop = words.length == 1 ? 0 : 2;
        return new BooleanQuery.Builder()
                .add(new PhraseQuery(slop, TEXT, words), BooleanClause.Occur.SHOULD)
                .add(new BoostQuery(new PhraseQuery(slop, PATH_WORDS, words), PATH_BOOST), BooleanClause.Occur.SHOULD)
                .build();
    }

    /** The lines with the most words of the query, in the order of the note. */
    private static List<Line> lines(Analyzer analyzer, Set<String> words, String text) {
        record Scored(Line line, long score) {
        }
        List<Scored> scored = new ArrayList<>();
        String[] all = text.split("\n", -1);
        for (int i = 0; i < all.length; i++) {
            long score = terms(analyzer, all[i]).stream().filter(words::contains).distinct().count();
            if (score > 0) scored.add(new Scored(new Line(i + 1, shorten(analyzer, words, all[i].strip())), score));
        }
        return scored.stream()
                .sorted(Comparator.comparingLong(Scored::score).reversed())
                .limit(MAX_LINES)
                .map(Scored::line)
                .sorted(Comparator.comparingInt(Line::number))
                .toList();
    }

    /** A long line is cut around its first word of the query. */
    private static String shorten(Analyzer analyzer, Set<String> words, String line) {
        if (line.length() <= MAX_LINE_LENGTH) return line;
        int first = 0;
        try (TokenStream tokens = analyzer.tokenStream(TEXT, line)) {
            var word = tokens.addAttribute(CharTermAttribute.class);
            var place = tokens.addAttribute(org.apache.lucene.analysis.tokenattributes.OffsetAttribute.class);
            tokens.reset();
            while (tokens.incrementToken()) {
                if (words.contains(word.toString())) {
                    first = place.startOffset();
                    break;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        int start = Math.max(0, Math.min(first - MAX_LINE_LENGTH / 3, line.length() - MAX_LINE_LENGTH));
        int end = start + MAX_LINE_LENGTH;
        return (start > 0 ? "…" : "") + line.substring(start, end) + (end < line.length() ? "…" : "");
    }

    private static List<String> terms(Analyzer analyzer, String text) {
        List<String> out = new ArrayList<>();
        try (TokenStream tokens = analyzer.tokenStream(TEXT, text)) {
            CharTermAttribute word = tokens.addAttribute(CharTermAttribute.class);
            tokens.reset();
            while (tokens.incrementToken()) out.add(word.toString());
            tokens.end();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private static CharArraySet stopWords() {
        CharArraySet words = new CharArraySet(RussianAnalyzer.getDefaultStopSet(), true);
        words.addAll(EnglishAnalyzer.getDefaultStopSet());
        return words;
    }

    /** Words without case, accents and endings: Russian ones by the Snowball rules, English ones by Porter's. */
    private static final class WordAnalyzer extends Analyzer {

        private static final NormalizeCharMap YO = yo();
        private final CharArraySet stopWords;

        WordAnalyzer(CharArraySet stopWords) {
            this.stopWords = stopWords;
        }

        private static NormalizeCharMap yo() {
            NormalizeCharMap.Builder map = new NormalizeCharMap.Builder();
            map.add("ё", "е");
            map.add("Ё", "Е");
            return map.build();
        }

        @Override
        protected Reader initReader(String field, Reader reader) {
            return new MappingCharFilter(YO, reader);
        }

        @Override
        protected TokenStreamComponents createComponents(String field) {
            Tokenizer words = new StandardTokenizer();
            TokenStream out = new StopFilter(new LowerCaseFilter(words), stopWords);
            out = new SnowballFilter(new PorterStemFilter(new ASCIIFoldingFilter(out)), "Russian");
            return new TokenStreamComponents(words, out);
        }
    }
}
