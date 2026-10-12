# change-impact
Estimativa de impacto de mudanças em código Java combinando call graph (Spoon) e histórico de co-change (JGit). TCC - UFRGS.

O repositório analisado deve ser um projeto Maven de um único módulo, com o código em `src/main/java` e os testes em `src/test/java` na raiz.

## Execução

O programa recebe dois argumentos obrigatórios e um opcional: o caminho do repositório Java a analisar, a referência base para comparar (por exemplo, `origin/main`) e, opcionalmente, o caminho para o arquivo de classpath.

```powershell
mvn compile exec:java "-Dexec.args=C:/caminho/para/repositorio origin/main C:/caminho/para/classpath.txt"
```

A saída mostra os métodos alterados, os chamadores transitivos (call graph), o co-change de cada arquivo alterado, a comparação grafo × co-change e, no fim, o relatório de impacto: os arquivos de aplicação e de teste ordenados, com o motivo de cada um.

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
