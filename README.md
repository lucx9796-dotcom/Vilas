# VillageFit

Plugin para **Paper 1.21+** que corrige vilas e estruturas "bugadas" (flutuando, enterradas, com árvore/terreno dentro das casas) depois de:

- `/place structure|template|jigsaw` (vanilla)
- `//paste`, `//schem paste`, `//structure` (WorldEdit / FastAsyncWorldEdit)

## O que ele faz

Compara o terreno antes e depois do comando e, nas colunas onde a estrutura entrou:

1. **Fundação** – preenche abaixo da construção até achar chão (terra/areia/pedra conforme o terreno; sobre água também).
2. **Limpeza interna** – remove terreno, árvores, plantas e água que ficaram dentro das casas.
3. **Limpeza acima** – remove terra/árvores até N blocos acima de prédios (caminhos não são afetados).

## Instalação

1. Baixe o `VillageFit.jar` em *Releases* (ou do artifact do Actions).
2. Coloque em `plugins/` e reinicie o servidor.

## Build

Requer Java 21 e Maven:

```bash
mvn package
# saída: target/VillageFit.jar
```

## Comandos e permissões

| Comando | Descrição | Permissão |
|---|---|---|
| `/villagefit reload` | Recarrega a config | `villagefit.admin` |
| `/villagefit toggle` | Liga/desliga | `villagefit.admin` |

## Configuração

Veja [`config.yml`](src/main/resources/config.yml): raio de análise, profundidade da fundação, comandos do WorldEdit monitorados, delays, etc.

## Limitações

- O WorldEdit **não é dependência**: o plugin detecta o comando e analisa a área ao redor do jogador. Com `//paste -o` (origem original) aumente `worldedit.radius`.
- Em colagens muito grandes/lentas do FAWE, ajuste `worldedit.delay-ticks` e `retries`.
- Coordenadas `^` (locais) no `/place` não são suportadas; usa-se a posição de quem executou.
- Colagens atravessam chunks não gerados: eles são gerados para a comparação.

## Licença

MIT
