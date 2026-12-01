package ua.knu.promptlab.lab5;

import ua.knu.promptlab.Config;
import ua.knu.promptlab.lab4.Bm25Search;
import ua.knu.promptlab.lab4.Chunk;
import ua.knu.promptlab.lab4.Chunker;
import ua.knu.promptlab.lab4.Corpus;
import ua.knu.promptlab.lab4.CorpusLoader;
import ua.knu.promptlab.lab4.Embedder;
import ua.knu.promptlab.lab4.EmbeddingBundle;
import ua.knu.promptlab.lab4.EmbeddingCache;
import ua.knu.promptlab.lab4.Prefixes;
import ua.knu.promptlab.lab4.Rrf;
import ua.knu.promptlab.lab4.VectorSearch;

import java.util.List;

/**
 * Лабораторна 5. Інструмент search_regulations — гібридний пошук лаби 4 без змін: нарізка «за пунктами + заголовок», вектор
 * (gemini-embedding-2, кеш ембедингів викладача) + BM25 (Lucene), злиття RRF (k = 60, топ-20 з кожного списку), перші 5 шматків.
 * Корпус — як у лабі 4: target/lab4-corpus (якщо лабу 4 вже запускали) або завантаження з efund.cnu.edu.ua; у MOCK — три вигадані положення.
 * Кожен пошук — один запит ембединга (текст запиту з префіксом); однакові запити беруться з кешу target/lab4-embeddings.tsv.
 */
public final class RegSearch implements AutoCloseable {

    public static final int TOP = 5;

    private final List<Chunk> chunks;
    private final VectorSearch vectors;
    private final Bm25Search bm25;
    private final Embedder embedder;
    private final String info;
    private int searches;

    public RegSearch(List<Chunk> chunks, List<float[]> vecs, Embedder embedder, String info) {
        this.chunks = chunks;
        this.vectors = new VectorSearch(chunks, vecs);
        this.bm25 = new Bm25Search(chunks, false);
        this.embedder = embedder;
        this.info = info;
    }

    // java.util.logging тримає логери слабкими посиланнями — тримаємо самі
    private static final java.util.logging.Logger LUCENE_LOG = java.util.logging.Logger.getLogger("org.apache.lucene");
    private static final java.util.logging.Logger PDFBOX_LOG = java.util.logging.Logger.getLogger("org.apache.pdfbox");

    static void quietLibraries() {
        LUCENE_LOG.setLevel(java.util.logging.Level.SEVERE);
        PDFBOX_LOG.setLevel(java.util.logging.Level.SEVERE);
    }

    /**
     * Корпус і індекс за налаштуваннями (як Lab4Run): MOCK — вигадані положення й імітація ембедингів на {@code mockBaseUrl};
     * інакше — CorpusLoader лаби 4 і ключ Gemini (GEMINI_API_KEY — потрібен і тим, хто генерує через Claude).
     */
    public static RegSearch load(boolean mock, String mockBaseUrl, long delayMs) {
        quietLibraries();
        Corpus corpus = Corpus.load(mock);
        List<Corpus.Text> docs;
        String info;
        if (mock) {
            docs = CorpusLoader.loadMock(corpus);
            info = "3 вигадані положення «Умовного університету» (MOCK)";
        } else {
            CorpusLoader loader = CorpusLoader.fromSettings();
            System.out.println("  Положення (" + corpus.documents().size() + " шт.): кеш target/lab4-corpus → папка " + loader.pdfDir() + " → efund.cnu.edu.ua …");
            docs = loader.load(corpus);
            CorpusLoader.Stats st = loader.stats();
            info = corpus.documents().size() + " положень (з кешу лаби 4: " + st.fromCache() + ", з PDF у папці: " + st.fromFolder() + ", завантажено: " + st.downloaded() + ")";
        }
        String key = mock ? "mock-key" : Config.geminiKey();
        if (key == null) {
            throw new IllegalStateException("""

                    Не знайдено GEMINI_API_KEY — він потрібен для пошуку в положеннях (ембединги gemini-embedding-2) НАВІТЬ тоді, коли агент працює на Claude.
                      1) створіть ключ на https://aistudio.google.com/apikey (безкоштовно);
                      2) впишіть його у файл .env після GEMINI_API_KEY=;
                      3) або перевірте запуск без ключа: конфігурація «Лаба 5 (MOCK)».
                    """);
        }
        String model = Config.setting("LAB_EMBED_MODEL") == null ? Embedder.DEFAULT_MODEL : Config.setting("LAB_EMBED_MODEL");
        Embedder emb = new Embedder(mock ? mockBaseUrl : Config.geminiBaseUrl(), key.strip(), model, Embedder.DIM, Embedder.DEFAULT_BATCH, delayMs,
                EmbeddingCache.fromSettings(Config.isTrueSetting("LAB_NO_CACHE"), mock), EmbeddingBundle.fromResources(mock, model, Embedder.DIM), 0);
        List<Chunk> chunks = Chunker.chunk(docs, Chunker.Strategy.POINTS_HEADER);
        List<float[]> vecs = emb.embed(chunks.stream().map(Chunk::embedText).toList());
        return new RegSearch(chunks, vecs, emb, info + "; " + chunks.size() + " шматків «за пунктами + заголовок»"
                + (emb.embedded() > 0 ? "; проіндексовано вашим ключем: " + emb.embedded() : "; ембединги шматків — з кешу викладача"));
    }

    public String info() {
        return info;
    }

    public int searches() {
        return searches;
    }

    /** Скільки запитів batchEmbedContents зроблено (ембединги пошукових запитів, яких не було в кеші). */
    public int embedRequests() {
        return embedder.requests();
    }

    public int size() {
        return chunks.size();
    }

    /** Гібридний пошук: вектор + BM25, RRF, перші 5. */
    public List<VectorSearch.Hit> search(String query) {
        searches++;
        float[] qv = embedder.embed(List.of(Prefixes.query(query))).get(0);
        List<VectorSearch.Hit> vh = vectors.search(qv, Rrf.DEPTH);
        List<VectorSearch.Hit> bh = bm25.search(query, Rrf.DEPTH);
        return Rrf.fuse(List.of(vh, bh), TOP);
    }

    @Override
    public void close() {
        bm25.close();
    }
}
