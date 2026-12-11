# Ferramentas Oracle do Autcom

O projeto tem um cliente JDBC de consulta e um runner local de procedures para as conexões `OPSProjetos` e `OPS`. O runner reutiliza por padrão o arquivo local `C:\projetos\auditoria\backend\.env` do backend Auditoria, respeitando `APP_CONFIG_PROFILE` e os aliases permitidos pelo perfil. Defina `OPS_RUNNER_CONFIG` para apontar a outro arquivo. Se o arquivo do Auditoria não estiver disponível, usa `.env.ops.local`.

## Runner de procedures

Inicie o servidor local em PowerShell:

```powershell
.\run-procedure-runner.ps1
```

Abra `http://127.0.0.1:8765/`. O servidor escuta somente em loopback. Teste a conexão antes de carregar a assinatura; o runner consulta `ALL_ARGUMENTS` pela conexão selecionada e exige recarregar os parâmetros quando a conexão ou a procedure mudar.

O suporte inicial aceita `IN CLOB` com JSON objeto/array, `IN VARCHAR2`, `IN NUMBER` e `OUT CLOB`. O texto JSON é validado, mas enviado sem parse/serialize por bind CLOB. Parâmetros `IN NUMBER` aceitam inteiros e decimais com sinal opcional e ponto decimal; o valor segue como texto pelo navegador e é convertido para `BigDecimal` no Java antes do bind JDBC. A tela avisa que um `COMMIT` interno da procedure não pode ser desfeito pelo rollback externo. O rollback fica selecionado por padrão; desmarcá-lo exige confirmação explícita na tela e no backend.

O runner não chama procedures automaticamente. Teste a conexão na tela antes de carregar parâmetros ou executar. Não use a procedure de referência como primeiro teste sem comprovar que a chamada é autorizada e sem DML.

## Cliente de consultas SQL

`OpsOracle.java` executa uma única consulta `SELECT` em transação Oracle `READ ONLY`.

## Verificar a conexão

No PowerShell, na pasta do projeto:

```powershell
.\run-oracle.ps1 -Connection OPSProjetos -Probe
```

## Executar uma análise

Salve uma consulta em um arquivo `.sql` iniciando com `SELECT` e execute:

```powershell
.\run-oracle.ps1 -Connection OPSProjetos -File .\consulta.sql -MaxRows 500
```

O resultado sai em CSV no terminal. O limite padrão é 500 linhas; o máximo permitido é 100.000. O cliente aceita uma única instrução `SELECT`, rejeita `SELECT FOR UPDATE` e não aceita comandos de escrita.

## Dependências locais

- JDK 16 ou superior; recomenda-se JDK 21.
- Oracle JDBC `ojdbc11.jar`. O script usa `C:\oracle\instantclient_23_26\ojdbc11.jar` por padrão; defina `ORACLE_JDBC_JAR` para apontar a outro arquivo.
- Credenciais lidas dos arquivos de ambiente locais; `.env.ops.local` está excluído do Git.

Aliases aceitos: `OPSProjetos` (também `OPS_Projetos`) e `OPS`.
