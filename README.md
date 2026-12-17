# Integration Tester para Oracle

Cliente de consultas e servidor local para testar procedures via JDBC.

## Estrutura

- `src/main/java/` — código Java do cliente SQL, servidor e simulador.
- `web/` — telas do executor e do simulador.
- `scripts/` — configuração compartilhada pelos dois comandos PowerShell da raiz.
- `build/` — classes geradas na compilação local.
- `private/` — consultas e arquivos locais fora do Git.

## Configuração

1. Instale o JDK 16 ou superior (recomendado 21) e coloque o driver em **lib/ojdbc11.jar** ou defina **ORACLE_JDBC_JAR** no ambiente ou no arquivo local. Use barras normais nos caminhos.
2. Copie **.env.example** para **.env.local** sem sobrescrever um arquivo existente. Preencha os dados fictícios com valores locais. O formato é Java Properties em UTF-8. Para escolher outro arquivo use **ORACLE_CONFIG_FILE**.
3. Em **APP_CONFIG_PROFILE**, indique o perfil ativo. Para cada perfil use uma lista ordenada como **CONNECTIONS_DEVELOPMENT=Demo,Teste**. O primeiro alias é o padrão. O cliente rejeita aliases fora do perfil.
4. Para cada alias defina HOST, PORT, SERVICE, USER e PASSWORD com o prefixo do alias em maiúsculas sem sublinhados seguido de **_DB_**. Por exemplo, **DEMO_DB_HOST**. Variáveis de ambiente de mesmo nome têm prioridade. Para separar as credenciais use **CREDENTIALS_FILE** com caminho relativo ao arquivo de configuração ou absoluto.
5. Mantenha segredos fora do Git. Use **private/** para consultas e resultados locais. Reinicie o servidor após mudar o perfil.

## Iniciar a aplicação

No Windows, dê dois cliques em `iniciar.bat`. O navegador abre o [menu principal](http://127.0.0.1:8765/). Mantenha a primeira janela do servidor aberta. Novos cliques reutilizam o servidor. Para encerrar, pressione Ctrl+C na primeira janela.

Após testar a conexão, digite três ou mais caracteres do nome da view, SQL Table Macro, procedure ou pacote. A busca mostra até 20 sugestões qualificadas por schema. Clique ou use as setas e Enter para carregar colunas ou parâmetros. Também é possível informar o nome completo. A seleção consulta somente metadados.

## Runner de procedures

Inicie o servidor local em PowerShell:

```powershell
.\run-procedure-runner.ps1
```

Escolha [Executor de procedures](http://127.0.0.1:8765/procedures) no menu. O servidor escuta somente em loopback. Teste a conexão antes de carregar a assinatura. O runner consulta `ALL_ARGUMENTS` pela conexão selecionada e exige recarregar os parâmetros quando a conexão ou a procedure mudar.

O suporte inicial aceita `IN CLOB` com JSON objeto/array, `IN VARCHAR2`, `IN NUMBER` e `OUT CLOB`. O texto JSON é validado, mas enviado sem parse/serialize por bind CLOB. Parâmetros `IN NUMBER` aceitam inteiros e decimais com sinal opcional e ponto decimal; o valor segue como texto pelo navegador e é convertido para `BigDecimal` no Java antes do bind JDBC. A tela avisa que um `COMMIT` interno da procedure não pode ser desfeito pelo rollback externo. O rollback fica selecionado por padrão; desmarcá-lo exige confirmação explícita na tela e no backend.

O runner não chama procedures automaticamente. Teste a conexão na tela antes de carregar parâmetros ou executar. Para o primeiro teste, escolha uma rotina autorizada sem DML.

## Simulador de integração

O mesmo servidor disponibiliza uma tela independente em [http://127.0.0.1:8765/simulador](http://127.0.0.1:8765/simulador).

1. Escolha e teste a conexão. O teste vale por dez minutos.
2. Escolha **View** ou **SQL Table Macro** e pesquise o objeto. Use `NOME` ou `SCHEMA.NOME`, sem parênteses.
3. Para views, carregue as colunas e informe ao menos um filtro de igualdade. Os filtros são combinados com `AND`. Para macros, clique em **Carregar parâmetros** e preencha todos os argumentos. Use ponto para decimais.
4. Execute a consulta e alterne entre tabela e JSON. **Copiar JSON** copia o array exibido, com os nomes originais das colunas. Não há chamada a um gateway externo.

No Oracle 19c, a busca de macros usa a declaração `SQL_MACRO` em `ALL_SOURCE`. São aceitas funções independentes válidas com fonte visível e parâmetros IN VARCHAR2, CHAR ou NUMBER. O simulador lê a ordem em `ALL_ARGUMENTS`, exige valores inclusive para parâmetros com padrão e executa `SELECT * FROM schema.macro(?, ...)` com binds JDBC. As colunas são descobertas na execução. Campos de texto preservam zeros à esquerda.

A consulta usa uma transação de leitura e retorna até 500 linhas. Refine os filtros ou parâmetros se a resposta exceder o limite de tamanho (cerca de dois milhões de caracteres). São aceitas colunas CHAR, NCHAR, VARCHAR2, NVARCHAR2, NUMBER, FLOAT, DATE, TIMESTAMP, CLOB e NCLOB. Datas e LOBs são exibidos como texto.

## Cliente de consultas SQL

`src/main/java/OracleQuery.java` executa uma única consulta `SELECT` em transação Oracle `READ ONLY`.

## Verificar a conexão

No PowerShell, na pasta do projeto:

```powershell
.\run-oracle.ps1 -Connection Demo -Probe
```

## Executar uma análise

Salve uma consulta em um arquivo `.sql` iniciando com `SELECT` e execute:

```powershell
.\run-oracle.ps1 -Connection Demo -File .\consulta.sql -MaxRows 500
```

O resultado sai em CSV no terminal. O limite padrão é 500 linhas; o máximo permitido é 100.000. O cliente aceita uma única instrução `SELECT`, rejeita `SELECT FOR UPDATE` e não substitui as permissões de leitura do banco.
