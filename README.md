# change-impact
Estimativa de impacto de mudanças em código Java combinando call graph (Spoon) e histórico de co-change (JGit). TCC - UFRGS.

O repositório analisado deve ser um projeto Maven de um único módulo, com o código em `src/main/java` e os testes em `src/test/java` na raiz. O layout anterior ao Maven (`src/java` e `src/test`) também é aceito.

## Execução

O programa recebe dois argumentos obrigatórios e um opcional: o caminho do repositório Java a analisar, a referência base para comparar (por exemplo, `origin/main`) e, opcionalmente, o caminho para o arquivo de classpath.

```powershell
mvn compile exec:java "-Dexec.args=C:/caminho/para/repositorio origin/main C:/caminho/para/classpath.txt"
```

A saída mostra os métodos alterados, os chamadores transitivos (call graph), o co-change de cada arquivo alterado, a comparação grafo × co-change e, no fim, o relatório de impacto: os arquivos de aplicação e de teste ordenados, com o motivo de cada um. No relatório, o grafo é usado nas duas direções: os chamadores transitivos e os métodos chamados diretamente pela mudança.

O arquivo de classpath deve conter as dependências do projeto analisado. Em projetos Maven, gere-o a partir do diretório do projeto com:

```powershell
mvn dependency:build-classpath "-Dmdep.outputFile=classpath.txt"
```

O separador entre as entradas do classpath depende do sistema operacional: `;` no Windows e `:` no Linux/macOS. Se não for informado o terceiro argumento, o programa executa sem classpath adicional.

## Avaliação e diagnóstico

A avaliação e o diagnóstico de despacho dinâmico têm `main` próprio. Como o `exec:java` está configurado para a classe `Main`, eles são executados com `java` direto, usando o classpath da própria ferramenta. Os comandos abaixo são executados na pasta deste projeto e funcionam no PowerShell e no Git Bash. A pasta `output/` é ignorada pelo Git.

Compilar e gerar o classpath da ferramenta (este é diferente do classpath do repositório analisado; refazer só quando o `pom.xml` mudar):

```powershell
mvn -q compile
mkdir output
mvn -q dependency:build-classpath "-Dmdep.outputFile=output/tool-cp.txt"
```

### Avaliação

Para cada commit histórico, cada arquivo de aplicação alterado é tratado como a mudança, e cada abordagem tenta prever os outros arquivos alterados no commit. Tudo é calculado no commit pai, para não usar informação do próprio commit. Argumentos: repositório, classpath do repositório, commit final, número de commits (padrão 100) e arquivo CSV de saída (padrão `evaluation.csv`).

```powershell
java -cp "target/classes;$(cat output/tool-cp.txt)" changeimpact.Evaluation C:/caminho/para/repositorio C:/caminho/para/classpath.txt <commit-final> 100 output/evaluation.csv
```

O terminal mostra o progresso e, no fim, a tabela com as médias por categoria (aplicação e teste) e abordagem. O CSV tem uma linha por consulta e abordagem. Com 100 commits do Apache Commons CSV, a execução leva cerca de 12 minutos.

### Diagnóstico de despacho dinâmico

Mede quantos chamadores o call graph perde por chamadas via interface/supertipo e por for-each. Argumentos: repositório, classpath do repositório e uma ou mais chaves de método (`pacote.Classe#assinatura`).

```powershell
java -cp "target/classes;$(cat output/tool-cp.txt)" changeimpact.DispatchDiagnostic C:/caminho/para/repositorio C:/caminho/para/classpath.txt "org.apache.commons.csv.CSVParser#nextRecord()"
```

### Cache de métodos alterados

O co-change por método lê os métodos alterados de cada commit de um cache incremental. A primeira execução num repositório processa o histórico inteiro (de minutos a uma hora); as seguintes processam só os commits novos. Argumentos: repositório, commit final, arquivo do cache, máximo de commits novos e, opcionalmente, chaves de método para consultar o co-change.

```powershell
java -cp "target/classes;$(cat output/tool-cp.txt)" changeimpact.MethodHistory C:/caminho/para/repositorio <commit-final> output/methods-<projeto>.tsv 100000
```

### Avaliação no ALEXANDRIA e comparação com o ATHENA

Segue o protocolo do ATHENA (Yan et al., FSE 2024): cada método alterado num commit do ALEXANDRIA é uma consulta, e os outros métodos alterados no mesmo commit são a resposta certa. Cada abordagem ordena todos os métodos de aplicação do projeto no commit pai, e as métricas (MRR, MAP, Hit@10) são calculadas como no ATHENA, nos recortes projeto inteiro, mesmo arquivo e outros arquivos. Precisa do cache de métodos do repositório.

Dados esperados em `output/`: o `alexandria.csv` do [repositório do ATHENA](https://github.com/yanyanfu/Athena) em `output/alexandria/` e os resultados publicados do ATHENA (arquivo `results.zip` do pacote de replicação) em `output/athena/<modelo>/athena_<recorte>.csv`.

```powershell
java -cp "target/classes;$(cat output/tool-cp.txt)" changeimpact.AlexandriaEvaluation output/alexandria/alexandria.csv apache/commons-compress C:/caminho/para/commons-compress C:/caminho/para/classpath.txt <commit-final> output/methods-commons-compress.tsv output/alexandria-compress.csv output/athena/GraphCodeBERT output/athena/UniXcoder output/athena/TFIDF
```

Os testes de significância (Wilcoxon pareado com correção de Holm) leem esses resultados:

```powershell
python analysis/compare.py .
```

### Experimento com agente no ALEXANDRIA

Mede se o contexto da ferramenta ajuda um agente de código (Claude Code) na mesma tarefa: para uma consulta sorteada por commit, o agente puro e o agente com o relatório da ferramenta devolvem os métodos que mudam junto com o método-semente.


```powershell
java -cp "target/classes;$(cat output/tool-cp.txt)" changeimpact.AlexandriaAgentCases output/alexandria/alexandria.csv apache/commons-compress C:/caminho/para/commons-compress C:/caminho/para/classpath.txt <commit-final> output/methods-commons-compress.tsv C:/agent-cases output/agent/queries.csv
```

Rodar o agente (pela assinatura; antes, `claude auth login`)

```powershell
python analysis/run_agent.py output/agent/queries.csv C:/agent-cases prompts/agent output/agent/runs --limit 3
```

O `--limit 3` é o piloto. A rodada completa usou 3 repetições (o script pula as sessões que já têm resposta):

```powershell
python analysis/run_agent.py output/agent/queries.csv C:/agent-cases prompts/agent output/agent/runs --reps 3
```

Calcular as métricas do ATHENA (MRR, MAP, Hit@10) para cada sessão, nos três recortes. O tamanho do corpus de cada consulta vem das saídas da avaliação no ALEXANDRIA:

```powershell
java -cp "target/classes;$(cat output/tool-cp.txt)" changeimpact.AgentMetrics output/agent/queries.csv output/agent/runs output/agent/metrics.csv output/alexandria-compress.csv output/alexandria-lang.csv
```

Testes de significância (Wilcoxon pareado com correção de Holm): agente com contexto contra agente puro, os dois contra a ferramenta, o ATHENA e o TF-IDF, e as comparações de esforço, estabilidade e versão do Claude Code:

```powershell
python analysis/agent_compare.py .
```
