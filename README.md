# change-impact
Estimativa de impacto de mudanças em código Java combinando call graph (Spoon) e histórico de co-change (JGit). TCC - UFRGS.

## Execução

O programa recebe três argumentos: o caminho do repositório Java a analisar, a referência base para comparar (por exemplo, `origin/master`) e o caminho para o arquivo de classpath.

```powershell
mvn compile exec:java "-Dexec.args=C:/caminho/para/repositorio origin/master C:/caminho/para/classpath.txt"
```