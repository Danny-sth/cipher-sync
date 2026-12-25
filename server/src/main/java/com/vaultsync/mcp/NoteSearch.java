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
import org.apache.lucene.document.FieldType;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.IndexOptions;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.ReaderUtil;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.PhraseQuery;
import org.apache.lucene.search.PrefixQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TopScoreDocCollectorManager;
import org.apache.lucene.store.ByteBuffersDirectory;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The words of the notes, and the search in them: finds the notes that hold every word of a query,
 * in any grammatical form, best first. It lives in memory only and holds readable words, so it must
 * not outlive the access to the notes: {@link #close()} lets go of it.
 */
final class NoteSearch implements AutoCloseable {

    private static final int MAX_NOTES = 15;
    private static final int MAX_LINES = 3;
    private static final int MAX_LINE_LENGTH = 240;
    /** A word in the name of a note says more about it than one in its text. */
    private static final float PATH_BOOST = 3;
    private static final String PATH = "path";
    private static final String HASH = "hash";
    private static final String PATH_WORDS = "pathWords";
    private static final String TEXT = "text";
    private static final Pattern QUOTED = Pattern.compile("\"([^\"]+)\"");

    private static final Analyzer WORDS = new WordAnalyzer(stopWords());
    /** The index holds every word: a query of nothing but words such as "до" or "not" looks for them. */
    private static final Analyzer ALL_WORDS = new WordAnalyzer(CharArraySet.EMPTY_SET);
    /** Where each word stands is kept with it, so the lines to show are found without reading the notes again. */
    private static final FieldType WITH_OFFSETS = withOffsets();

    private final IndexWriter writer;
    private final SearcherManager searchers;

    NoteSearch() {
        try {
            writer = new IndexWriter(new ByteBuffersDirectory(), new IndexWriterConfig(ALL_WORDS).setCommitOnClose(false));
            searchers = new SearcherManager(writer, null);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    record Line(int number, String text) {
    }

    /** @param lines the lines that show why the note was found; empty when only its path has the words */
    record Hit(String path, List<Line> lines) {
    }

    /** @param total how many notes were found, of which {@code hits} are the best */
    record Result(long total, List<Hit> hits) {
    }

    /** Gives the text of a found note. */
    interface Texts {
        /**
         * @param hash what {@link #put} was given with the text that was indexed
         * @return exactly that text, or null for a note that is to be passed over
         */
        String of(String path, String hash);
    }

    /** Takes a note in, in place of what it was before. {@link #refresh()} makes it found. */
    void put(String path, String hash, String text) {
        Document note = new Document();
        note.add(new StringField(PATH, path, Field.Store.YES));
        note.add(new StoredField(HASH, hash));
        note.add(new TextField(PATH_WORDS, path.substring(0, path.length() - ".md".length()), Field.Store.NO));
        note.add(new Field(TEXT, text, WITH_OFFSETS));
        try {
            writer.updateDocument(new Term(PATH, path), note);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void remove(String path) {
        try {
            writer.deleteDocuments(new Term(PATH, path));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void refresh() {
        try {
            searchers.maybeRefreshBlocking();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        try {
            searchers.close();
            writer.rollback();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @param prefix what the paths begin with, or null for the whole vault */
    Result search(String query, String prefix, Texts texts) {
        Analyzer analyzer = terms(WORDS, query).isEmpty() ? ALL_WORDS : WORDS;
        Set<String> words = new LinkedHashSet<>(terms(analyzer, query));
        if (words.isEmpty()) throw new VaultException("the query holds no word to look for");
        try {
            IndexSearcher searcher = searchers.acquire();
            try {
                TopDocs found = searcher.search(parse(analyzer, query, prefix), new TopScoreDocCollectorManager(MAX_NOTES, Integer.MAX_VALUE));
                List<Hit> hits = new ArrayList<>();
                for (ScoreDoc doc : found.scoreDocs) {
                    Document note = searcher.storedFields().document(doc.doc);
                    String text = texts.of(note.get(PATH), note.get(HASH));
                    if (text != null) hits.add(new Hit(note.get(PATH), lines(places(searcher, doc.doc, words), text)));
                }
                return new Result(found.totalHits.value(), hits);
            } finally {
                searchers.release(searcher);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Every word, and every phrase in quotes, has to be in the note: in its text or in its path. */
    private static Query parse(Analyzer analyzer, String query, String prefix) {
        BooleanQuery.Builder all = new BooleanQuery.Builder();
        Matcher quoted = QUOTED.matcher(query);
        while (quoted.find()) {
            List<String> phrase = terms(analyzer, quoted.group(1));
            if (!phrase.isEmpty()) all.add(inTextOrPath(phrase), BooleanClause.Occur.MUST);
        }
        for (String word : new LinkedHashSet<>(terms(analyzer, QUOTED.matcher(query).replaceAll(" ")))) {
            all.add(inTextOrPath(List.of(word)), BooleanClause.Occur.MUST);
        }
        if (prefix != null && !prefix.isEmpty()) all.add(new PrefixQuery(new Term(PATH, prefix)), BooleanClause.Occur.FILTER);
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

    /** A word of the query in the text of a note. */
    private record Place(int offset, String word) {
    }

    /** Where the words of the query stand in the text of a note, in its order. */
    private static List<Place> places(IndexSearcher searcher, int doc, Set<String> words) throws IOException {
        List<LeafReaderContext> leaves = searcher.getIndexReader().leaves();
        LeafReaderContext leaf = leaves.get(ReaderUtil.subIndex(doc, leaves));
        List<Place> places = new ArrayList<>();
        for (String word : words) {
            PostingsEnum postings = leaf.reader().postings(new Term(TEXT, word), PostingsEnum.OFFSETS);
            if (postings == null || postings.advance(doc - leaf.docBase) != doc - leaf.docBase) continue;
            for (int i = postings.freq(); i > 0; i--) {
                postings.nextPosition();
                places.add(new Place(postings.startOffset(), word));
            }
        }
        places.sort(Comparator.comparingInt(Place::offset));
        return places;
    }

    /** The lines with the most words of the query, in the order of the note. */
    private static List<Line> lines(List<Place> places, String text) {
        record Scored(Line line, int score) {
        }
        List<Scored> scored = new ArrayList<>();
        int number = 1;
        int start = 0;
        for (int i = 0; i < places.size(); ) {
            int first = places.get(i).offset();
            for (int next = text.indexOf('\n', start); next >= 0 && next < first; next = text.indexOf('\n', start)) {
                start = next + 1;
                number++;
            }
            int end = text.indexOf('\n', start);
            if (end < 0) end = text.length();
            Set<String> words = new HashSet<>();
            for (; i < places.size() && places.get(i).offset() < end; i++) words.add(places.get(i).word());
            scored.add(new Scored(new Line(number, shorten(text.substring(start, end), first - start)), words.size()));
        }
        return scored.stream()
                .sorted(Comparator.comparingInt(Scored::score).reversed())
                .limit(MAX_LINES)
                .map(Scored::line)
                .sorted(Comparator.comparingInt(Line::number))
                .toList();
    }

    /** A long line is cut around its first word of the query, which stands at {@code word}. */
    private static String shorten(String whole, int word) {
        String line = whole.strip();
        if (line.length() <= MAX_LINE_LENGTH) return line;
        int first = word - whole.indexOf(line);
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

    private static FieldType withOffsets() {
        FieldType type = new FieldType(TextField.TYPE_NOT_STORED);
        type.setIndexOptions(IndexOptions.DOCS_AND_FREQS_AND_POSITIONS_AND_OFFSETS);
        type.freeze();
        return type;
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
