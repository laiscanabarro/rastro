# Prompts do experimento com agente

Lidos por `analysis/run_agent.py`. `{{seed}}` vira o conteúdo do `seed.txt` do caso (arquivo, nome e código do método-semente) e `{{report}}`, o do `report.txt` (o relatório da ferramenta). O script se recusa a rodar enquanto algum arquivo tiver `TODO`.

O `schema.json` (formato da resposta) já está pronto, porque está amarrado ao gabarito: arquivo + nome do método sem parâmetros, como no ALEXANDRIA (construtor = nome da classe), até 20 métodos, cada um com um motivo curto.

## O que decidir ao escrever

1. **Idioma.** O código, o `seed.txt` e o relatório estão em inglês; prompts em inglês evitam misturar idiomas.
2. **A tarefa, no sentido do gabarito.** O gabarito são os métodos que mudaram no mesmo commit. Pedir "métodos que provavelmente vão precisar mudar junto", e não "métodos afetados" ou "que podem quebrar", que são outra pergunta.
3. **Escopo.** Só código de aplicação (`src/main/java`, ou `src/java` nos commits antigos do commons-lang), sem testes: é o corpus do ATHENA e da ferramenta. Um teste citado conta como erro.
4. **Tamanho e ordem da lista.** Até 20 (o mesmo do relatório), do mais provável para o menos provável. Um método não citado conta como não encontrado; citar mais nunca piora o RR, mas pode baixar o AP do ATHENA.
5. **Não dar pistas que a ferramenta e o ATHENA não têm.** Não dizer que é uma correção de bug, nem citar ALEXANDRIA, ATHENA, commit ou experimento. "O desenvolvedor vai alterar este método" basta.
6. **Como apresentar o relatório (só no `context.txt`).** De forma neutra: é a saída de uma ferramenta, que pode estar incompleta ou errada, e o agente decide o que usar. Nem "confie nele" nem "desconfie dele", senão o resultado mede a instrução, não o contexto.
7. **A única diferença entre as condições é o relatório.** O texto da tarefa precisa ser idêntico nos dois arquivos; qualquer outra diferença vira explicação alternativa para o resultado.
8. **Exploração.** O agente só tem `Read`, `Grep` e `Glob`, presos à pasta do projeto. Pode-se dizer que ele pode explorar o código; não pedir que rode testes ou use Git (não tem como).
