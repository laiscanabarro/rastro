# change-impact
Estimativa de impacto de mudanças em código Java combinando call graph (Spoon) e histórico de co-change (JGit). TCC - UFRGS.

## Execução

O programa recebe dois argumentos obrigatórios e um opcional: o caminho do repositório Java a analisar, a referência base para comparar (por exemplo, `origin/main`) e, opcionalmente, o caminho para o arquivo de classpath.

```powershell
mvn compile exec:java "-Dexec.args=C:/caminho/para/repositorio origin/main C:/caminho/para/classpath.txt"
```

O arquivo de classpath deve conter as dependências do projeto analisado. Em projetos Maven, gere-o a partir do diretório do projeto com:

```powershell
mvn dependency:build-classpath "-Dmdep.outputFile=classpath.txt"
```

O separador entre as entradas do classpath depende do sistema operacional: `;` no Windows e `:` no Linux/macOS. Se não for informado o terceiro argumento, o programa executa sem classpath adicional.