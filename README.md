# Rede de Telas (nome provisório)

Sistema para uma rede de telas com anúncios:

- **nuvem/** — a central (Cloudflare Workers, plano grátis): painel para o celular (Android ou iPhone), telas, programação, clientes, financeiro e relatórios. O cliente recebe um link com o relatório de exibições.
- **app/** — app da TV Box: mostra um código, você cadastra no painel e ela passa a programação. Guarda tudo no aparelho (continua passando sem internet) e conta as exibições.

TVs sem TV Box podem abrir o link da tela no navegador da própria TV.

Publicação: a Cloudflare publica a central (pasta nuvem) a cada envio, e o GitHub gera o APK já apontando para https://central-telas.anthonyolyma7.workers.dev.
