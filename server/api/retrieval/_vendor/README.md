# MLX BGE cross-encoder

`bge_mlx.py` is the unmodified `rerank.py` from
[nikioth/bge-reranker-v2-m3-mlx-8bit](https://huggingface.co/nikioth/bge-reranker-v2-m3-mlx-8bit/blob/854192ba5f1139a58a6c251db81778ad9ab0caa7/rerank.py),
revision `854192ba5f1139a58a6c251db81778ad9ab0caa7`.
SHA256: `dbba5893ada2223d87a98325143d0e56dcdf597744e6fea5b84723d52acdac25`.
Its Apache-2.0 license is retained in `LICENSE.bge-mlx`.

The application imports the network/layer implementation only. The adapter in
`retrieval/mlx_reranker.py` adds batching, concurrency control, configured token
limits and local-only loading. It uses the existing **original, unquantized
BAAI/bge-reranker-v2-m3** checkpoint and tokenizer. It does not download the
community quantized checkpoint or invoke this file's CLI.
