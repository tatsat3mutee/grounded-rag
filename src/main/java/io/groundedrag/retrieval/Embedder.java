package io.groundedrag.retrieval;

import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.embedding.EmbeddingModel;

/**
 * Wraps the Spring AI {@link EmbeddingModel} with what the rest of the app needs: a stable model
 * identity (stored on every document so a model change is detectable), batching, and a
 * dimension check that fails fast instead of corrupting the index.
 *
 * <p>Most open embedding models are asymmetric: they were trained with one instruction in front of
 * questions and another (or none) in front of passages, and lose accuracy without it. Hosted APIs
 * that need none leave both prefixes empty.
 */
public class Embedder {

    private final EmbeddingModel model;
    private final String modelName;
    private final int dimensions;
    private final int batchSize;
    private final String queryPrefix;
    private final String documentPrefix;

    public Embedder(EmbeddingModel model, String modelName, int dimensions, int batchSize) {
        this(model, modelName, dimensions, batchSize, "", "");
    }

    public Embedder(EmbeddingModel model, String modelName, int dimensions, int batchSize, String queryPrefix,
            String documentPrefix) {
        this.queryPrefix = queryPrefix;
        this.documentPrefix = documentPrefix;
        this.model = model;
        this.modelName = modelName;
        this.dimensions = dimensions;
        this.batchSize = Math.max(1, batchSize);
    }

    public String modelName() {
        return modelName;
    }

    /**
     * What a stored vector was made with. The prefix in front of passages changes the vector as much as the
     * model does, so it is part of it; without a prefix this is the model name alone.
     */
    public String documentIdentity() {
        return documentPrefix.isBlank() ? modelName : modelName + " with prefix \"" + documentPrefix.strip() + "\"";
    }

    public int dimensions() {
        return dimensions;
    }

    /** Embeds a question. */
    public float[] embed(String text) {
        return check(model.embed(queryPrefix + text));
    }

    /** Embeds passages. */
    public List<float[]> embedAll(List<String> texts) {
        List<float[]> out = new ArrayList<>(texts.size());
        for (int from = 0; from < texts.size(); from += batchSize) {
            List<String> batch = texts.subList(from, Math.min(texts.size(), from + batchSize)).stream()
                    .map(t -> documentPrefix + t).toList();
            for (float[] v : model.embed(batch)) {
                out.add(check(v));
            }
        }
        return out;
    }

    private float[] check(float[] v) {
        if (v.length != dimensions) {
            throw new IllegalStateException("Embedding model '" + modelName + "' returned " + v.length
                    + " dimensions but rag.embedding.dimensions is " + dimensions
                    + ". The pgvector column is fixed-size; re-create the index for a new model.");
        }
        return v;
    }
}
