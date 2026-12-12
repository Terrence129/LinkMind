-- Optional. Run outside a transaction after comparing recall on this corpus.
CREATE INDEX CONCURRENTLY memory_embedding_cosine ON memory_embedding USING hnsw(e5_small_v1 public.vector_cosine_ops);
