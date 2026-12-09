-- Os buscadores devolvem páginas de busca, lista, categoria e blog junto com as de produto. Cada loja passa a ter um padrão
-- (regex sobre a URL inteira) que identifica a página de PRODUTO; só essas viram oferta/link afiliado.
-- Sem padrão (NULL), qualquer link da loja vale, que é o caso de lojas criadas na tela Lojas até alguém preencher.
ALTER TABLE affiliate_platforms ADD COLUMN product_url_regex VARCHAR(500);

-- /Nome-do-produto-i.<loja>.<item> (também /amp/...) ou /product/<loja>/<item>; fora: /search, /list, /blog
UPDATE affiliate_platforms SET product_url_regex = '^https?://[^/?#]+/([^?#]*-i\.\d+\.\d+|product/\d+/\d+)' WHERE slug = 'shopee-br';
-- produto.mercadolivre.com.br/MLB-<id>-..., /<nome>/p/MLB<id> (catálogo) ou /<nome>/up/MLBU<id>; fora: lista.mercadolivre.com.br
UPDATE affiliate_platforms SET product_url_regex = '^https?://(produto\.mercadolivre\.com\.br/MLB-?\d+|[^/?#]+/[^?#]*/(p|up)/MLBU?\d+)' WHERE slug = 'mercado-livre';
-- .../dp/<ASIN> ou .../gp/product/<ASIN>; fora: /s?k=, /b?node=, /gp/bestsellers
UPDATE affiliate_platforms SET product_url_regex = '^https?://[^/?#]+/([^?#]*/)?(dp|gp/product)/[A-Z0-9]{10}' WHERE slug = 'amazon-br';
-- /<nome>/p/<código>/...; fora: /busca/, páginas de categoria (/s/)
UPDATE affiliate_platforms SET product_url_regex = '^https?://[^/?#]+/[^?#]*/p/[a-z0-9]+(/|\?|#|$)' WHERE slug = 'magalu';
-- /<nome>-<id>-<id>.html na raiz; fora: /cabelos/modelador/..., blog.sephora.com.br
UPDATE affiliate_platforms SET product_url_regex = '^https?://[^/?#]+/[^/?#]+-\d+-\d+\.html' WHERE slug = 'awin-sephora';
