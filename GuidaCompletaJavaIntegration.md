# IBM DataStage e Java: guida completa

Copre l'integrazione tra DataStage 11.7 e Java, il codice di esempio di questo
repository e l'estrattore JSON `json-extractor`. Il codice sorgente non è
riportato: si trova nella cartella `json-extractor/` del repository.

Indice:

1. Risposte brevi
2. Gli stage Java di DataStage
3. JavaPackTransformer e JavaBeansTransformer
4. Architettura e ciclo di vita
5. Riferimento API
6. Tipi di dato
7. Reject, RCP e parallelismo
8. Il codice del repository
9. Build, deploy e configurazione
10. Estrattore JSON
11. Logging
12. Test in locale con i mock
13. Problemi comuni
14. Fonti

## 1. Risposte brevi

- **Perché vedo solo "Java Integration"?** Java Client e Java Transformer sono
  stage più vecchi (Java Pack), deprecati e tolti dalla palette. Java Integration
  è il loro sostituto.
- **La differenza è a livello di codice?** In Java Integration sì: lo stage è
  sempre lo stesso e il comportamento dipende dalla classe scelta in *User class*
  e dai link collegati. I sei job di `Sample.dsx` usano tutti `JavaStagePX`.
- **JavaPackTransformer e JavaBeansTransformer?** Il primo usa la **vecchia API**
  (`com.ascentialsoftware.jds.Stage`) ed esiste per compatibilità. Il secondo usa
  la **nuova API** (`Processor`) e rappresenta le righe come oggetti JavaBean.
- **L'estrattore JSON è fattibile?** Sì, con un `Processor` basato sulle colonne,
  sul modello di `Transformer.java`. Vedi il capitolo 10.

## 2. Gli stage Java di DataStage

| | Java Client | Java Transformer | Java Integration |
|---|---|---|---|
| Famiglia | Java Pack | Java Pack | Connector |
| Stato | Deprecato | Deprecato | Raccomandato per i nuovi job |
| Classe base | `jds.Stage` | `jds.Stage` | `Processor`, `jds.Stage` oppure una UDF |
| Ruolo | Estremo del flusso: sorgente, target o lookup (da verificare) | Trasformazione: 1 input, 1 output, 1 reject facoltativo | Sorgente, target, transformer o lookup |
| Job parallel | Sì | Sì | Sì |
| Job server | Sì | Sì | **No** |

- Per un job **server** serve uno dei vecchi stage.
- I vecchi stage sono ancora utilizzabili: nel repository tree aprire
  *Stage Types > Parallel* (o *Server*) e trascinarli sul canvas o sulla palette.
- Il Connector Migration Tool migra Java Client e Java Transformer **parallel**
  verso Java Integration.
- Il nome "Transformer" compare in tre contesti diversi: lo stage *Transformer*
  standard (derivazioni, senza Java), lo stage *Java Transformer* (Java Pack) e
  la classe di esempio `Transformer.java`. Non sono collegati tra loro.

### Come Java Integration sceglie cosa eseguire

| Classe in *User class* | Modalità | Esempio |
|---|---|---|
| Estende `Processor`, usa `getValue`/`setValue` | Per colonne | `Transformer`, `RCP`, `IntValueGenerator` |
| Estende `Processor`, usa `getObject`/`putObject` | JavaBean | `JavaBeansTransformer` |
| Estende `com.ascentialsoftware.jds.Stage` | Compatibilità Java Pack | `JavaPackTransformer` |
| Classe qualunque, *Use user-defined function* = Yes | UDF: si sceglie un metodo | `UserDefinedFunction` |

La compatibilità è visibile nel bytecode: in `ccjava-api.jar` la classe
`jds.Stage` è un involucro che delega ogni chiamata a
`com.ibm.is.cc.javastage.connector.CC_JavaPackProcessor`. Quella classe non è in
`ccjava-api.jar`; i DSX caricano anche `ccjava.jar`, dove è presumibile che si
trovi.

## 3. JavaPackTransformer e JavaBeansTransformer

Leggono lo stesso file e fanno quasi lo stesso lavoro (maiuscole, reject se
trovano `*`), ma con API diverse.

| | `JavaPackTransformer` | `JavaBeansTransformer` |
|---|---|---|
| Estende | `com.ascentialsoftware.jds.Stage` | `com.ibm.is.cc.javastage.api.Processor` |
| API | Java Pack (vecchia) | Java Integration (nuova) |
| Riga | `Row`, colonne per **indice** | `InputBean` / `OutputBean`, proprietà Java |
| Valori | Letti e scritti come `String` | Tipizzati (`long`, `Date`, `Double`...) |
| Ciclo | **Una riga per chiamata** a `process()`; il codice di ritorno dice se continuare | **Un solo** `process()` che cicla fino a `readRecord() == null` |
| Lettura / scrittura | `readRow()` / `writeRow()` | `readRecord()` / `writeRecord()` |
| Reject | `rejectRow(row)`, senza motivo | `RejectRecord` con `ERRORTEXT` e `ERRORCODE` |
| Link di reject nel DSX | Output con `IsRejectLink = 1` | Reject link con `RejectDataElement` |
| Validazione | Non prevista dalla classe base | `validateConfiguration()`, `getCapabilities()` |
| Proprietà custom | Una sola stringa, `getUserProperties()` | Tipizzate per stage o link |
| Configurazione extra | Nessuna | *Configure* > *Browse Objects* > mapping proprietà/colonna |
| Uso consigliato | Solo codice già esistente | Schema fisso, modello a oggetti |

Come si comportano i due `process()`:

- **Java Pack** (`JavaPackTransformer`): lo stage richiama `process()` più
  volte. A ogni chiamata il metodo legge una riga con `readRow()`; se non ce ne
  sono più restituisce `OUTPUT_STATUS_END_OF_DATA` (3), altrimenti crea la riga
  di output con `createOutputRow()`, la valorizza per indice con
  `setValueAsString`, la scrive con `writeRow()` (o `rejectRow()`) e restituisce
  `OUTPUT_STATUS_READY` (1).
- **Java Integration con JavaBean** (`JavaBeansTransformer`): `process()` è
  chiamato una volta e contiene un ciclo. Legge con `readRecord()` finché non
  riceve `null`, ottiene l'`InputBean` con `getObject()`, valorizza un
  `OutputBean`, lo inserisce nel record con `putObject()` e scrive con
  `writeRecord()`. La classe dichiara i bean con `getBeanForInput` e
  `getBeanForOutput`.

`Transformer.java` è la terza variante: nuova API, ma accesso per colonna
(`getValue("firstname")`). **Per un JSON con output variabile è quella giusta**:
con i bean, ogni nuova colonna richiede di modificare la classe, ricompilare e
rifare il mapping.

## 4. Architettura e ciclo di vita

```text
                 processo player (uno per partizione)
  stage a     ┌──────────────────────────────────────┐     stage a
  monte ────► │ pxbridge ► connector JavaStage ► JVM │ ──► valle
   input      │            ► la tua classe           │     output / reject
              └──────────────────────────────────────┘
```

Nel codice OSH generato lo stage è l'operatore `pxbridge` con connector
`JavaStage` (`CC_JavaConnectorLibrary`). Il classpath del connector comprende
`ccapi.jar`, `ccjava-api.jar` e `ccjava.jar`; il proprio JAR va in *Classpath*.

| Metodo di `Processor` | Obbligatorio | Scopo | Default |
|---|---|---|---|
| `getCapabilities()` | no | Numero di link ammessi | `null` |
| `getUserPropertyDefinitions()` | no | Proprietà mostrate da *Configure* | `null` |
| `getBeanForInput/Output(Link)` | no | Classe bean del link | `null` |
| `validateConfiguration(cfg, isRuntime)` | **sì** | Memorizza i link, valida | astratto |
| `getConfigurationErrors()` | no | Messaggi se la validazione è `false` | `null` |
| `initialize()` | no | Apertura risorse | vuoto |
| `process()` | **sì** | Elabora i record | astratto |
| `terminate(boolean)` | no | Chiusura risorse | vuoto |
| `getColumnMetadataForInput/Output(Link)` | no | Metadati per l'importazione colonne | `null` |
| `getAdditionalOutputColumns(...)` | no | Colonne aggiunte con RCP | `null` |

Sequenza delle chiamate:

| Dove | Chiamate |
|---|---|
| Design-time (Designer, *Configure*) | costruttore, `getCapabilities`, `getUserPropertyDefinitions`, `validateConfiguration(cfg, false)`, `getConfigurationErrors` se `false`, `getBeanForInput/Output` |
| Conductor (solo con RCP attivo su un output) | costruttore, `getCapabilities`, `validateConfiguration` se la classe usa bean di output, `getBeanForOutput` e `getAdditionalOutputColumns` per ogni output con RCP |
| Ogni player | costruttore, `getCapabilities`, `validateConfiguration(cfg, true)`, `getConfigurationErrors` se `false`, `getBeanForInput/Output`, `initialize()`, `process()` per ogni wave, `terminate(isAborted)` |

- `initialize()` e `terminate(boolean isAborted)` sono chiamati una volta per
  player; `isAborted` è `true` se il job è stato interrotto.
- Un'eccezione da `initialize`, `process` o `terminate` interrompe il job e il
  suo messaggio finisce nel log.
- `process()` viene richiamato finché c'è input disponibile e può leggere
  quante righe vuole a ogni chiamata; uno stage con soli output lo riceve una
  volta sola.

Indicazioni:

- `validateConfiguration` viene usato sia a design-time sia a runtime. Deve
  essere ripetibile: azzerare la lista errori e non aprire risorse esterne.
- Se restituisce `false`, implementare anche `getConfigurationErrors()`:
  altrimenti non c'è alcun messaggio da mostrare.
- `new Capabilities()` ha `isWaveGenerator = true` e massimi a `-1` (nessun
  limite). Un minimo negativo diventa 0. Per un transformer impostare
  **esplicitamente** `setIsWaveGenerator(false)`.
- `getCapabilities()` che restituisce `null` significa capacità di default.

## 5. Riferimento API

Firme estratte da `lib/ccjava-api.jar` (bytecode Java 6, versione 50).

| Tipo | Membri principali |
|---|---|
| `Configuration` | `getInputLink(i)`, `getOutputLink(i)`, `getStreamOutputLink(i)`, `getInputLinkCount()`, `getOutputLinkCount()`, `getStreamOutputLinkCount()`, `getRejectLinkCount()`, `getUserProperties()`, `getNodeNumber()`, `getNodeCount()`, `getRuntimeEnvironment()`, `getSparseLookupMode()`, `getDataChannel()` |
| `Link` | `getLinkType()`, `getLinkIndex()`, `getColumnCount()`, `getColumnMetadata()`, `getColumn(indice\|nome)`, `getUserProperties()`, `subtractColumnList(Link)` |
| `InputLink` | `readRecord()`, `getAssociatedRejectLink()` |
| `OutputLink` | `getOutputRecord()`, `getOutputRecord(InputRecord)`, `getRejectRecord(InputRecord)`, `writeRecord(...)`, `writeWaveMarker()`, `isRcpEnabled()` |
| `InputRecord` | `getValue(indice\|nome)`, `getObject()` |
| `OutputRecord` | `setValue(indice\|nome, Object)`, `setValueAsString(indice\|nome, String)`, `putObject(bean)`, `copyColumnsFromInputRecord(InputRecord)`, `getOfLink()` |
| `RejectRecord` | `setErrorText(String)`, `setErrorCode(int)`, `getOfLink()` |
| `ColumnMetadata` | `getName()`, `getIndex()`, `getType()`, `getSQLType()`, `getSQLTypeName()`, `getPrecision()`, `getScale()`, `isNullable()`, `isKey()`, `isUnicode()`, `isSigned()`, `hasMicrosecondResolution()`, `getDescription()`, `getDerivation()`, `getDataElementName()`, `getNativeType()` |
| `PropertyDefinition` | `(nome, default, etichetta, descrizione, Scope)`; scope `STAGE`, `LINK`, `INPUT_LINK_ONLY`, `OUTPUT_LINK_ONLY` |
| `Logger` | `debug`, `information`, `warning`, `fatal`, `isDebugEnabled()`, `setComponentID()` (max 8 caratteri) |
| `ColumnTransferBehavior` | `DISABLE_AUTOMATIC_TRANSFER` (0), `COPY_COLUMNS_FROM_SINGLE_INPUT_TO_ALL_OUTPUTS` (1), `..._ALL_INPUTS_TO_SINGLE_OUTPUT` (2), `..._FIRST_INPUT_TO_ALL_OUTPUTS` (4) |
| `SparseLookupMode` | `NOT_SPARSE`, `CONTINUE`, `DROP`, `FAIL`, `REJECT` |
| `DataChannel` | `sendTo(...)`, `receiveFrom(...)`: scambio tra nodi (costanti conductor/player) |
| `ConnectorException` | Eccezione runtime con numero messaggio facoltativo |

Comportamenti da conoscere:

- **Nomi di colonna** senza distinzione tra maiuscole e minuscole in
  `getValue`, `setValue` e `getColumn`. `getColumn(nome)` restituisce `null` se
  la colonna non esiste; `getValue`/`setValue` lanciano
  `IllegalArgumentException`.
- **`setValue`** si aspetta il tipo di `ColumnMetadata.getType()` (capitolo 6).
  Un tipo sbagliato non dà errore subito, ma `ClassCastException` in
  `writeRecord`. `IllegalArgumentException` immediata per numeri fuori
  intervallo o `null` su colonna NOT NULL; su colonna nullable `null` imposta
  l'indicatore di null.
- **`setValueAsString`** converte la stringa nel tipo della colonna; gli
  interi seguono le regole di `strtoll()` del C.
- **`getOutputRecord()`** crea un record nuovo e vuoto a ogni chiamata;
  restituisce `null` su un link di reject. `getOutputRecord(input)` parte dai
  valori dell'input (lettura-modifica-scrittura).
- **`getRejectRecord(input)`** restituisce `null` su un link normale e
  `IllegalArgumentException` se il reject non è associato al link di input.
- **`writeRecord(null)`** non fa nulla; un record creato per un altro link dà
  `IllegalArgumentException`. I metodi di scrittura lanciano
  `UnsupportedOperationException` a design-time.
- **Trasferimento automatico delle colonne.** Con un input e uno o più output,
  per default (`COPY_COLUMNS_FROM_SINGLE_INPUT_TO_ALL_OUTPUTS`) le colonne di
  output **non valorizzate** dal codice ricevono il valore della colonna
  omonima del record di input corrente. Si disattiva con
  `capabilities.setColumnTransferBehavior(ColumnTransferBehavior.DISABLE_AUTOMATIC_TRANSFER)`.
  Le altre due modalità sono dichiarate ma non ancora supportate.
- **`Link.getLinkIndex()`** corrisponde all'ordine in *Link Ordering* nel
  Designer. `getUserProperties()` di un link può restituire `null`.
- **`TimeMicroseconds`** estende `java.sql.Time` e conserva i microsecondi
  (`valueOf("hh:mm:ss.ffffff")`).

API Java Pack (`com.ascentialsoftware.jds`):

| Tipo | Membri principali |
|---|---|
| `Stage` | `initialize()`, `process()`, `terminate()`, `abort()`, `readRow()`, `writeRow()`, `rejectRow()`, `createInputRow/OutputRow/RejectRow()`, `hasInputLink/OutputLink/ReferenceLink/RejectLink()`, `getUserProperties()`, `isJobStopped()`, `info/warn/fatal/trace()` |
| `Stage` (ritorni) | `OUTPUT_STATUS_READY` 1, `OUTPUT_STATUS_NOT_READY` 2, `OUTPUT_STATUS_END_OF_DATA` 3 |
| `Row` / `Column` | Valori come `String`, `byte[]` o tipo SQL, per indice; metadati colonna |

Il JAR contiene anche `api.extensions` (metadati e funzioni design-time
avanzate), che non serve per un transformer.

## 6. Tipi di dato

Il tipo Java passato a `setValue` deve corrispondere a quello atteso.

| DataStage | Java |
|---|---|
| Char, VarChar, LongVarChar, NChar, NVarChar, LongNVarChar | `String` |
| TinyInt | `Short` |
| SmallInt | `Integer` |
| **Integer** | **`Long`** |
| **BigInt** | **`java.math.BigInteger`** |
| Bit | `Integer` (`Boolean` solo con bean o UDF) |
| Decimal, Numeric | `java.math.BigDecimal` |
| Real | `Float` |
| Float | `Float` |
| Double | `Double` |
| Date | `java.sql.Date` |
| Time | `java.sql.Time` (millisecondi) o `TimeMicroseconds` |
| Timestamp | `java.sql.Timestamp` |
| Binary, VarBinary, LongVarBinary | `byte[]` |

Le righe in grassetto sono la trappola più comune: Integer **non** è un
`Integer` Java. Coerentemente, `IntValueGenerator` scrive `(long) value` in una
colonna Integer.

`ColumnMetadata.getType()` restituisce la classe attesa per la colonna; per
`SQL_TYPE_UNKNOWN` è `String`. Un `null` su colonna NOT NULL dà
`IllegalArgumentException` già in `setValue`.

## 7. Reject, RCP e parallelismo

**Reject.** Collegare un link di reject allo stage, ottenerlo con
`inputLink.getAssociatedRejectLink()`, creare il record con
`getRejectRecord(inputRecord)` e scriverlo. `ERRORCODE` e `ERRORTEXT` vanno
abilitati nelle proprietà del reject (nei DSX: `RejectDataElement`). Se manca il
link, decidere esplicitamente: far fallire il job è preferibile al perdere righe.

**RCP** (Runtime Column Propagation). Si abilita per progetto e per link. Con un
solo input, lo stage aggiunge alle uscite con RCP attivo le colonne di input
assenti. Propaga colonne **esistenti**: non crea colonne dalle chiavi JSON.

**Parallelismo.** Ogni player esegue una propria istanza; nessuno stato `static`
è condiviso tra player. Una trasformazione riga-per-riga come quella JSON non ha
bisogno di coordinamento. Una sorgente sì: senza `getNodeNumber()` e
`getNodeCount()` ogni nodo genererebbe gli stessi dati.

**Wave marker.** `writeWaveMarker()` delimita blocchi di dati; riguarda sorgenti
come `IntValueGenerator`, non l'estrattore JSON.

## 8. Il codice del repository

| File | Ruolo |
|---|---|
| `src/.../*.java` | Nove sorgenti di esempio |
| `lib/ccjava-api.jar` | API per compilare |
| `build.xml` | Build Ant: `jars/Samples.jar` e javadoc |
| `Sample.dsx` | Sei job parallel e il parameter set `JavaIntegrationSamples` (esportati dalla 8.7) |
| `data/*.txt` | Dati di prova, con e senza microsecondi |
| `docs/SampleGettingStarted.html` | Guida IBM originale (2012) |

| Classe | Link | Cosa insegna | Attenzione |
|---|---|---|---|
| `Transformer` | 1 in, 1 out, reject | Accesso per colonne | Copia per **indice**: input e output devono avere lo stesso ordine. Mette in maiuscolo **tutte** le stringhe |
| `JavaBeansTransformer` | 1 in, 1 out, reject | JavaBean | `NullPointerException` se `lastname` è null; `income` di `OutputBean` mai valorizzato |
| `JavaPackTransformer` | 1 in, 1 out, reject | Vecchia API | Scarta se **una qualunque** colonna è null o contiene `*`, non solo `firstname` |
| `RCP` | 1 in, 1 out | Propagazione colonne | `NullPointerException` su nomi null |
| `IntValueGenerator` | 0 in, 1 out | Sorgente, proprietà, wave, nodi | Accetta 0 ma il messaggio dice "1 to 100"; `m_errors` non viene azzerata |
| `UserDefinedFunction` | 2 in, 1 out | Metodo come UDF (un link per argomento) | `NullPointerException` su null |
| `InputBean`, `OutputBean`, `UDFOutputBean` | - | Modelli bean | I primitivi non rappresentano i null |

Altre note:

- In `Transformer` e `JavaBeansTransformer`, senza link di reject le righe
  scartate **spariscono senza avvisi**.
- Nella UDF il `double` di input è gestito da
  `com.ibm.is.cc.javastage.beans.DoubleBean`, un bean fornito da IBM.
- Per importare il DSX da un client non inglese può servire adattare
  `CharacterSet="CP1252"` al proprio code page.
- `Sample.dsx` contiene in un'annotazione il package errato
  `com.ibm.is.cc.javastage.sample` (manca la `s`).

## 9. Build, deploy e configurazione

1. **Versione Java.** Java 8 è stato provato sull'engine di destinazione e
   funziona; `json-extractor` produce bytecode Java 8. La pagina IBM 11.7 cita
   ancora Java 6 SDK. Con un altro engine verificare la JVM usata dallo stage:
   un JAR troppo recente dà `UnsupportedClassVersionError`.
2. **Sample.** `ant clean build`. `build.xml` usa target 1.6: con JDK 11 le
   sorgenti compilano con avvisi (provato); da JDK 12 il target 6 non esiste più.
3. **Dipendenze.** `ccjava-api.jar` sempre `provided`. Le librerie JSON vanno
   messe nel *Classpath* o incluse in un JAR unico (`maven-shade-plugin`), meglio
   se con *relocation* di Jackson per evitare conflitti con altre versioni.
4. **Copia.** JAR sull'engine tier, leggibile dall'utente dei job, su **tutti** i
   nodi se l'ambiente è cluster/grid.
5. **Stage.** *Classpath* (meglio come parametro, es. `#PS.usercp#`), *User class*
   con *Select*, *Heap size*, eventuali opzioni JVM. Nei DSX gli elementi del
   classpath interno sono separati da `;`; provare il separatore sul proprio
   engine.
6. **Configure.** Apre l'editor delle proprietà custom o del mapping bean.
7. **Compilare ed eseguire** il job, poi controllare log, output e reject.

## 10. Estrattore JSON

### Esito

**Fattibile.** Il punto chiave: a runtime `output.getColumnMetadata()` elenca le
colonne disegnate sul link di output. La classe le usa come elenco delle chiavi
da estrarre. Aggiungere una colonna nel Designer non richiede modifiche Java.

Dato in input il JSON `{"utente": {"nome": "Mario", "cognome": "Rossi"}, "matricola": "ID01", "data_aggiornamento": "2026-11-30"}`:

| Colonna di output | Tipo | Risultato |
|---|---|---|
| `nome` | VarChar | `Mario` |
| `cognome` | VarChar | `Rossi` |
| `matricola` | VarChar | `ID01` |
| `data_Aggiornamento` | Date | `2026-11-30` |
| `utente` | VarChar | `{"nome":"Mario","cognome":"Rossi"}` |
| `id` (colonna di input) | Integer | copiata invariata |

### Regole

Per ogni colonna di output, in ordine:

1. **Percorso esplicito**, se presente in `JsonMapping`.
2. **Colonna di input con lo stesso nome**: copiata.
3. **Ricerca della chiave** nei JSON: vince il livello meno profondo; nome esatto,
   poi senza distinzione di maiuscole.
4. Nulla trovato: `null`, o reject se la colonna è NOT NULL.

| Caso | Comportamento |
|---|---|
| Chiave assente o `null` | `null` (le due situazioni non sono distinte) |
| Stessa chiave due volte allo stesso livello, o in due JSON | Reject "chiave ambigua": usare `JsonMapping` |
| Oggetto o array | JSON in formato stringa |
| Elementi dentro un array | Solo con percorso: `/righe/0/codice` |
| JSON malformato, valore non convertibile | Reject con motivo; senza reject link il job fallisce |
| Colonna JSON null o vuota | Trattata come JSON assente |

L'ambiguità è un errore voluto: scegliere a caso produrrebbe dati sbagliati senza
avvisi. In un caso come `cliente.nome` e `agente.nome` serve comunque dire quale.
Un limite: l'ambiguità tra livelli diversi è risolta dal livello meno profondo,
quindi se quella chiave manca in una riga può essere presa una omonima più
profonda. Per i campi importanti preferire `JsonMapping`.

### Configurazione

| Proprietà | Dove | Esempio |
|---|---|---|
| `JsonColumns` | Stage | `payload` oppure `payload,dettagli` |
| `JsonMapping` (facoltativa) | Link di output | `nome_cliente=payload:/cliente/nome;nome_agente=payload:/agente/nome` |

I percorsi sono JSON Pointer (RFC 6901); dopo `:` vuoto si intende l'intero
documento.

### Com'è fatta la soluzione

Progetto Maven `json-extractor/`, in due parti:

| Parte | Contenuto | Nel JAR per DataStage |
|---|---|---|
| `src/main` | `JsonTransformer` (il `Processor` da indicare in *User class*) e `JsonFieldResolver` (parsing e ricerca nel JSON, senza API IBM) | Sì |
| `src/test` | Mock dei link, stub del logger, `LocalRunner`, test JUnit, scenari di prova | No |

**`JsonTransformer`**

- `getCapabilities`: un input, un output, reject facoltativo,
  `setIsWaveGenerator(false)`.
- `getUserPropertyDefinitions`: dichiara `JsonColumns` (stage) e `JsonMapping`
  (link di output), che compaiono in *Configure*.
- `validateConfiguration`: memorizza link, reject e nodo; controlla che le
  colonne di `JsonColumns` esistano in input e che ogni regola di `JsonMapping`
  sia ben formata e punti a colonne esistenti. Non scrive nel log e azzera gli
  errori a ogni chiamata; gli errori sono restituiti da
  `getConfigurationErrors`.
- `process`: per ogni record analizza le colonne JSON, poi valorizza ogni
  colonna di output secondo le regole sopra. Se la riga non è valida la manda
  al reject con `ERRORCODE` 1 e il motivo in `ERRORTEXT`; senza reject link
  rilancia l'errore e il job si interrompe. Conta righe lette, scritte e
  scartate.
- Conversione: il valore trovato diventa il tipo Java atteso dalla colonna
  (tabella del capitolo 6). Bit accetta anche `true`/`false`; Timestamp accetta
  la `T` del formato ISO. Se la conversione fallisce, il motivo indica il
  formato atteso per date e ore.
- I nomi di colonna sono confrontati senza distinzione di maiuscole, come fa
  l'API.

**`JsonFieldResolver`**

- Jackson configurato per rifiutare testo dopo il documento JSON, leggere i
  decimali come `BigDecimal` senza togliere gli zeri finali (`10.50` resta
  `10.50`) e non riportare il contenuto del JSON nei messaggi d'errore.
- Un JSON non valido diventa un errore su una riga, con posizione (riga e
  colonna).
- Ricerca della chiave livello per livello, senza entrare negli array; prima
  il nome esatto, poi senza distinzione di maiuscole; più occorrenze allo
  stesso livello sono un errore di ambiguità.
- Oggetti e array sono restituiti come JSON compatto in formato stringa.

**Build (`pom.xml`)**

- Bytecode Java 8.
- `ccjava-api` con scope `provided`: serve per compilare, a runtime la
  fornisce l'engine. Va installato una volta nel repository Maven locale con
  `mvn install:install-file` (groupId `com.ibm.is.cc.javastage`, artifactId
  `ccjava-api`, versione `11.7.0-local`), partendo da `lib/ccjava-api.jar`.
- Jackson incluso nel JAR con il plugin shade e rilocato in
  `it.datastage.json.shaded.jackson`, per evitare conflitti con altre versioni
  presenti sull'engine.
- Plugin exec configurato per avviare `LocalRunner` con lo scenario di esempio.

**Comandi** (dalla cartella `json-extractor`)

| Obiettivo | Comando |
|---|---|
| Test | `mvn test` |
| Scenario di esempio | `mvn test-compile exec:java` |
| Altro scenario, con debug | `mvn test-compile exec:java -Dexec.args="src/test/resources/scenari/due-json.json --debug"` |
| JAR per DataStage | `mvn package` → `target/json-extractor-1.0.0.jar` |

Il JAR prodotto è bytecode Java 8, contiene Jackson rilocato e non contiene
classi IBM né mock.

### Deploy

1. `mvn package` e copia di `target/json-extractor-1.0.0.jar` sull'engine, su
   tutti i nodi.
2. Nello stage Java Integration: *Classpath* con il percorso del JAR (meglio
   come parametro di job), *User class* `it.datastage.json.JsonTransformer`,
   *Configure* per `JsonColumns` e, se serve, `JsonMapping`.
3. Link di input con le colonne JSON, link di output con una colonna per ogni
   chiave da estrarre, reject link facoltativo con `ERRORTEXT` ed `ERRORCODE`.
4. Compilare ed eseguire il job; per la diagnostica `JAVASTAGE_API_DEBUG=1`.

### Cosa è stato provato e cosa no

Provato in locale con i mock: esempio completo, JSON malformato con e
senza reject, chiavi assenti e null, NOT NULL, conversioni (Integer, BigInt,
Decimal, Bit, Timestamp), array, due colonne JSON, chiavi ambigue, percorsi
espliciti, nomi di colonna con maiuscole diverse, errori di configurazione,
log e soglia dei reject (14 test JUnit).

Da provare su DataStage:

- editing di `JsonColumns` e `JsonMapping` (caratteri `;`, `=`, `/`);
- troncamento: il mock lo segnala, il codice non lo controlla;
- `LongVarChar`/`NVarChar` abbastanza ampi, e buffer dei link per JSON grandi;
- NLS e caratteri accentati; interazione con RCP (iniziare con RCP spento);
- prestazioni: ogni JSON viene analizzato una volta per riga, ma ogni colonna
  senza mapping lo riattraversa.

Altri limiti: un record di output per record di input (niente esplosione di
array); date solo `yyyy-MM-dd`, timestamp senza fuso orario; i motivi di
reject includono il valore non convertibile.

### Rapporto con `datastage-custom-json-parser`

Il prototipo nella cartella accanto è una buona base. Differenze da colmare:

| Nel prototipo | Da fare |
|---|---|
| `maven.compiler.release` 11 | Java 8, la JVM dell'engine |
| `JsonPathExtractor` richiede un percorso per colonna | Aggiungere la ricerca per nome |
| `numberValue()` rende `1234` un `Integer` | Convertire in base a `getSQLType()` (per Integer serve `Long`) |
| Decimali letti come `double` | `USE_BIG_DECIMAL_FOR_FLOATS` e decimali senza perdita degli zeri finali |
| `UppercaseProcessor` pretende colonne omonime e non spiega gli errori | Nuovo `Processor`, con `getConfigurationErrors()` |
| Nessun packaging di Jackson | Shade o JAR nel *Classpath* |
| Nessun reject | Reject link |

### Alternativa senza Java

Lo stage **Hierarchical Data** ha un passo *JSON Parser* che, con *String set*,
può leggere il JSON da una colonna di input, ma richiede uno schema.
Conviene con schema stabile o array da esplodere in righe; Java conviene se si
vuole scegliere i campi disegnando soltanto le colonne di output.

## 11. Logging

`com.ibm.is.cc.javastage.api.Logger` ha solo metodi statici.

| Metodo | ID messaggio | Note |
|---|---|---|
| `debug(String)`, `debug(int, String)` | IIS-CONN-JAVA-00011 | Ignorato di default; scritto con `JAVASTAGE_API_DEBUG=1` |
| `information(String)`, `information(int, String)` | IIS-CONN-JAVA-00012 | |
| `warning(String)`, `warning(int, String)` | IIS-CONN-JAVA-00013 | |
| `fatal(String)` | IIS-CONN-JAVA-00015 | A runtime interrompe il job |
| `isDebugEnabled()` | - | `true` con la variabile d'ambiente `JAVASTAGE_API_DEBUG=1` |
| `setComponentID(String)` | - | Componente nell'ID dei messaggi con numero proprio, max 8 caratteri; default `JAVA` |

**Dove finiscono i messaggi.** A runtime nel log del job (Director,
Operations Console); a design-time (per esempio durante *Configure*) nel log
del Connector Access Service, consultabile dalla Web console.

**Numeri propri.** Le varianti con `int` (da 0 a 99999) permettono messaggi
riconoscibili; l'ID ha forma IIS-*categoria*-*componente*-*numero*.

**Perché in locale serve uno stub.** Ogni metodo di `Logger` chiama
`com.ibm.is.cc.javastage.logging.CC_JavaLogger`, che non è in
`ccjava-api.jar`; sull'engine arriva dai JAR di DataStage. Fuori da
DataStage la prima chiamata dà quindi `NoClassDefFoundError`. `json-extractor`
include in `src/test` una classe con lo stesso nome che stampa sulla console e
conserva i messaggi per i test; non va nel JAR distribuito.

**Indicazioni.**

- Ogni player scrive i propri messaggi: con N nodi i messaggi di avvio sono N.
- Niente info o warning per ogni riga: il log del job diventa inutilizzabile.
  `JsonTransformer` registra i primi 10 reject e poi solo il riepilogo.
- Controllare `isDebugEnabled()` prima di costruire messaggi costosi.
- Non scrivere nel log valori che possono essere dati personali.
- Evitare `System.out`/`System.err`: la loro destinazione sull'engine non è
  documentata nelle pagine lette.

## 12. Test in locale con i mock

Tutte le interfacce dell'API (`Configuration`, `InputLink`, `OutputLink`,
`InputRecord`, `OutputRecord`, `RejectRecord`) si possono implementare con
classi semplici; `ColumnMetadataImpl` è già nell'API. `json-extractor` le
fornisce pronte e riutilizzabili con qualsiasi `Processor`.

| Classe | Cosa simula |
|---|---|
| `SqlTypes` | Crea le colonne (`ColumnMetadataImpl`) da nome e tipo DataStage; sa quale tipo Java si aspetta ogni tipo SQL |
| `MockInputLink` | Link di input: restituisce le righe preparate una alla volta, poi `null` |
| `MockOutputLink` | Link di output o di reject: raccoglie le righe scritte; per il reject aggiunge `ERRORTEXT` ed `ERRORCODE` |
| `MockOutputRecord` | Record di output con le stesse regole dell'API |
| `MockConfiguration` | Link, proprietà di stage e nodo corrente (per simulare un player diverso dal primo) |
| `StageRunner` | Esegue un `Processor` nella sequenza dello stage: capacità, validazione a design-time e a runtime, `initialize`, `process`, `terminate` |
| `Scenario` | Carica un job di prova da un file JSON |
| `LocalRunner` | Esegue uno scenario da riga di comando o da IDE e stampa input, output e reject |
| `CC_JavaLogger` (stub) | Sostituisce il logger DataStage in locale: stampa su console e conserva i messaggi per i test (capitolo 11) |

Per provare una classe a mano: si creano le colonne con `SqlTypes`, il link
di input con le sue righe, il link di output e, se serve, il reject associato
all'input; si mettono le proprietà di stage in una `MockConfiguration`; si
passa tutto a `StageRunner.run` insieme al `Processor`. Alla fine
`written()` del link di output restituisce le righe scritte. Per eseguire
un'altra classe con gli scenari: `LocalRunner scenario.json --class
nome.completo.Classe`.

I mock seguono i comportamenti documentati dell'API (capitolo 5): nomi di
colonna senza distinzione di maiuscole, `IllegalArgumentException` in
`setValue` per colonna inesistente o null su NOT NULL, `ClassCastException` in
`writeRecord` per tipo sbagliato, `null` da `getRejectRecord` su un link
normale. In più segnalano le stringhe più lunghe della colonna.

Non riproducono RCP, parallelismo, modalità JavaBean, il trasferimento
automatico delle colonne non valorizzate né le conversioni reali: il collaudo
finale resta su DataStage.

### Scenari

Uno scenario è un file JSON in `src/test/resources/scenari/` che descrive un
job:

| Campo | Contenuto |
|---|---|
| `descrizione` | Testo libero |
| `proprietaStage` | Proprietà custom dello stage, per esempio `JsonColumns` |
| `reject` | `true` (default) o `false` per simulare un job senza reject link |
| `input.colonne` | Elenco di colonne: `nome`, `tipo`, `nullable` (default `true`), `lunghezza` (facoltativa) |
| `input.righe` | Una riga per elemento: nome colonna → valore |
| `output.proprieta` | Proprietà del link di output, per esempio `JsonMapping` |
| `output.colonne` | Colonne di output, stesso formato dell'input |

- `tipo`: Char, VarChar, LongVarChar, NChar, NVarChar, LongNVarChar, TinyInt,
  SmallInt, Integer, BigInt, Bit, Decimal, Numeric, Real, Float, Double, Date,
  Time, Timestamp, Binary, VarBinary, LongVarBinary. Default VarChar.
- `lunghezza` attiva l'avviso quando una stringa è più lunga della colonna.
- Un valore di input scritto come oggetto o array viene passato come testo
  JSON; un JSON malformato va scritto come stringa.
- Date `yyyy-MM-dd`, ore `HH:mm:ss`, timestamp `yyyy-MM-dd HH:mm:ss`.

Scenari inclusi:

| File | Cosa prova |
|---|---|
| `esempio-utente.json` | L'esempio della richiesta, più un JSON malformato, una data in formato errato e una colonna volutamente corta |
| `due-json.json` | Due colonne JSON con la stessa chiave `id`, risolta con percorsi espliciti, e un elemento di array |

Risultato di `esempio-utente.json`:

| Riga | Esito | Dettaglio |
|---|---|---|
| 1 | Output | Mario, Rossi, ID01, 2026-11-30, `utente` come JSON |
| 2 | Output | Anna, Bianchi, ID02, data assente (null) |
| 3 | Reject | JSON non valido: manca una virgoletta (riga 1, colonna 33) |
| 4 | Reject | `30/11/2026` non è nel formato `yyyy-MM-dd` |

Il log riporta l'avvio, i due reject e il riepilogo "lette 4, scritte 2,
scartate 2"; il mock avvisa che `utente` (34 e 35 caratteri) supera la colonna
da 30. Fuori da DataStage `getSQLTypeName()` restituisce null, per questo il
motivo del reject dice "tipo SQL 9" invece di "Date".

### Test JUnit

| Test | Verifica |
|---|---|
| `estraeLeChiaviIndicateDalleColonneDiOutput` | L'esempio completo, con tipi corretti |
| `jsonMalformatoVaNelReject` | Reject con motivo, senza il contenuto del JSON |
| `senzaRejectLinkIlJobSiInterrompe` | Senza reject una riga non valida ferma il job |
| `chiaveAssenteDiventaNull` | Chiave assente e colonna JSON null |
| `percorsoEsplicitoVinceSullaRicerca` | `JsonMapping` ha la precedenza |
| `chiaveAmbiguaVaNelReject` | Due chiavi omonime allo stesso livello |
| `tipiConvertitiSecondoLaColonna` | Integer, BigInt, Decimal, Bit, Timestamp, array |
| `nomiDiColonnaSenzaDistinzioneDiMaiuscole` | Nomi in maiuscolo in proprietà e mapping |
| `ilMockSegnalaComeLApiTipiENullErrati` | Il mock si comporta come l'API |
| `configurazioneErrataRestituisceGliErrori` | Quattro errori di configurazione distinti |
| `ilLogRiportaAvvioRejectERiepilogo` | Messaggi di info e warning attesi |
| `ilDebugTracciaLaProvenienzaSenzaIValori` | Il debug non contiene dati |
| `lAvvisoPerRigaSiFermaAllaSoglia` | Al massimo 10 avvisi di reject nel log |
| `gliScenariDiEsempioSiCaricano` | Gli scenari inclusi funzionano |

## 13. Problemi comuni

| Sintomo | Causa probabile |
|---|---|
| Classe non elencata in *Select* | Classpath errato o JAR non leggibile dall'engine |
| `UnsupportedClassVersionError` | Compilato per una JVM più recente dell'engine |
| `NoClassDefFoundError` su Jackson | Dipendenze assenti dal *Classpath* o su un nodo |
| `NoClassDefFoundError: .../CC_JavaLogger` in locale | Uso di `Logger` fuori da DataStage senza lo stub (capitolo 11) |
| `ClassCastException` su `setValue` | Tipo Java errato (capitolo 6) |
| `validateConfiguration` fallisce senza messaggio | Manca `getConfigurationErrors()` |
| Righe mancanti senza errori | Scarto senza reject link |
| Proprietà custom non visibili | Manca `getUserPropertyDefinitions()` o non si è aperto *Configure* |
| Dati duplicati con più nodi | Sorgente che ignora `getNodeNumber()` |
| `OutOfMemoryError` | *Heap size* insufficiente (256 MB nella maggior parte dei sample) |

## 14. Fonti

Gli indirizzi sono scritti come testo, non come link: copiarli nel browser.

**Materiale del repository**

- Codice di esempio: `src/com/ibm/is/cc/javastage/samples/*.java`
- Job esportati: `Sample.dsx` (proprietà degli stage, classpath, link di reject)
- API: `lib/ccjava-api.jar`, firme e default letti dal bytecode
- Guida originale ai sample: `docs/SampleGettingStarted.html`
- Javadoc dell'API (copia locale di "Java Integration Stage API Document",
  generata nel 2013): `docs/JavaIntegration_API_Document/`

**Javadoc IBM (fonte delle regole su ciclo di vita, setValue, null, nomi di
colonna, trasferimento delle colonne, Logger)**

- Pagina dell'API, 11.7: `https://www.ibm.com/docs/en/iis/11.7.0?topic=code-java-integration-stage-api`
- File originali: `https://www.ibm.com/docs/api/v1/content/SSZJPZ_11.7.0/com.ibm.swg.im.iis.ds.javastage.api.doc/javadoc/index.html`
- Guida ai sample, 11.7: `https://www.ibm.com/docs/en/iis/11.7.0?topic=code-api-samples`

**Documentazione IBM consultata**

- Integrating Java code (Java Integration stage), 11.7: `https://www.ibm.com/docs/en/iis/11.7.0?topic=connections-java-code`
- Deprecated stages, 11.5: `https://www.ibm.com/support/knowledgecenter/en/SSZJPZ_11.5.0/com.ibm.swg.im.iis.conn.migtool.doc/topics/removal_stages_palette.html`
- Setting up the development environment, 11.7: `https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-setting-up-your-development-environment`
- Data types, 11.7: `https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-data-types`
- Runtime column propagation, 11.7: `https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-runtime-column-propagation`
- Rejecting records, 11.7: `https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-rejecting-records`
- Writing records to an output link, 11.7: `https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-writing-records-output-link`

**Consultate solo come estratto nei risultati di ricerca** (la pagina completa
non si è aperta)

- Logging messages (Java Integration stage): `https://dataplatform.cloud.ibm.com/docs/content/dstage/com.ibm.swg.im.iis.ds.javastage.usage.doc/topics/javastage_logging.html`
- Logging messages with custom IDs: `https://dataplatform.cloud.ibm.com/docs/content/dstage/com.ibm.swg.im.iis.ds.javastage.usage.doc/topics/javastage_log_msgs_custom_ids.html`
- Using the Java Transformer stage, 11.7: `https://www.ibm.com/docs/SSZJPZ_11.7.0/com.ibm.swg.im.iis.ds.pack.java.doc/topics/g_pack_javadesigner_Using_the_Java_Transformer_Stage.html`
- Structure of your Java program (Java Pack), 11.5: `https://www.ibm.com/docs/pl/SSZJPZ_11.5.0/com.ibm.swg.im.iis.ds.pack.java.doc/topics/r_pack_javadesigner_Structure_of_Your_Java_Program.html`
- JSON Parser step (Hierarchical Data stage): `https://dataplatform.cloud.ibm.com/docs/content/dstage/com.ibm.swg.im.iis.ds.stages.xml.core.usage.doc/topics/xml_json_parsingstep.html`
