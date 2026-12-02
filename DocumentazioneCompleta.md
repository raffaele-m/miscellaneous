# IBM DataStage e Java: documentazione completa

Copre l'integrazione tra DataStage 11.7 e Java, il codice di esempio di questo
repository e l'estrattore JSON `json-extractor`, con il codice completo.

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

Nel codice:

```java
// Java Pack: lo stage richiama process() finché non riceve END_OF_DATA
public int process() {
    Row in = readRow();
    if (in == null) return OUTPUT_STATUS_END_OF_DATA;   // 3
    Row out = createOutputRow();
    out.setValueAsString(0, in.getValueAsString(0));
    writeRow(out);
    return OUTPUT_STATUS_READY;                         // 1
}

// Java Integration con JavaBean: un'unica chiamata
public void process() throws Exception {
    InputRecord rec;
    while ((rec = m_inputLink.readRecord()) != null) {
        InputBean in = (InputBean) rec.getObject();
        OutputBean bean = new OutputBean();
        bean.setEmpno(in.getEmpno());
        OutputRecord out = m_outputLink.getOutputRecord();
        out.putObject(bean);
        m_outputLink.writeRecord(out);
    }
}
public Class<InputBean>  getBeanForInput(Link l)  { return InputBean.class; }
public Class<OutputBean> getBeanForOutput(Link l) { return OutputBean.class; }
```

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

Dato questo input:

```json
{ "utente": { "nome": "Mario", "cognome": "Rossi" },
  "matricola": "ID01", "data_aggiornamento": "2026-11-30" }
```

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

### Codice

Progetto Maven `json-extractor/`:

```text
json-extractor/
  pom.xml
  src/main/java/it/datastage/json/
    JsonTransformer.java          il Processor da indicare in "User class"
    JsonFieldResolver.java        parsing e ricerca nel JSON, senza API IBM
  src/test/java/it/datastage/json/
    LocalRunner.java              esegue uno scenario e stampa input, output, reject
    JsonTransformerTest.java      test JUnit
    mock/                         link, record, configurazione, ciclo di vita
  src/test/java/com/ibm/is/cc/javastage/logging/
    CC_JavaLogger.java            stub del logger DataStage (capitolo 11)
  src/test/resources/scenari/     job di prova
```

```bash
cd json-extractor
mvn install:install-file -Dfile=../lib/ccjava-api.jar -DgroupId=com.ibm.is.cc.javastage \
    -DartifactId=ccjava-api -Dversion=11.7.0-local -Dpackaging=jar   # una volta sola
mvn test                          # 14 test JUnit
mvn test-compile exec:java        # scenario di esempio
mvn test-compile exec:java -Dexec.args="src/test/resources/scenari/due-json.json --debug"
mvn package                       # target/json-extractor-1.0.0.jar per l'engine
```

Il JAR prodotto è bytecode Java 8, contiene Jackson rilocato in
`it.datastage.json.shaded.jackson` e non contiene classi IBM né mock.

`pom.xml`:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>it.datastage</groupId>
    <artifactId>json-extractor</artifactId>
    <version>1.0.0</version>
    <name>DataStage JSON extractor (Java Integration stage)</name>

    <properties>
        <!-- Bytecode Java 8: la JVM dell'engine verificata. -->
        <maven.compiler.release>8</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <jackson.version>2.15.3</jackson.version>
        <junit.version>5.10.1</junit.version>
        <!-- Classe avviata da "mvn exec:java" e scenario di default. -->
        <runner.scenario>src/test/resources/scenari/esempio-utente.json</runner.scenario>
    </properties>

    <dependencies>
        <!-- API DataStage: solo per compilare, a runtime la fornisce l'engine.
             Installarla una volta con mvn install:install-file. -->
        <dependency>
            <groupId>com.ibm.is.cc.javastage</groupId>
            <artifactId>ccjava-api</artifactId>
            <version>11.7.0-local</version>
            <scope>provided</scope>
        </dependency>
        <dependency>
            <groupId>com.fasterxml.jackson.core</groupId>
            <artifactId>jackson-databind</artifactId>
            <version>${jackson.version}</version>
        </dependency>
        <dependency>
            <groupId>org.junit.jupiter</groupId>
            <artifactId>junit-jupiter</artifactId>
            <version>${junit.version}</version>
            <scope>test</scope>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-compiler-plugin</artifactId>
                <version>3.11.0</version>
            </plugin>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-surefire-plugin</artifactId>
                <version>3.1.2</version>
            </plugin>
            <!-- JAR unico da copiare sull'engine: classi + Jackson rilocato.
                 Mock e stub del logger stanno in src/test e non vengono inclusi. -->
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-shade-plugin</artifactId>
                <version>3.5.1</version>
                <executions>
                    <execution>
                        <phase>package</phase>
                        <goals><goal>shade</goal></goals>
                        <configuration>
                            <createDependencyReducedPom>false</createDependencyReducedPom>
                            <relocations>
                                <relocation>
                                    <pattern>com.fasterxml.jackson</pattern>
                                    <shadedPattern>it.datastage.json.shaded.jackson</shadedPattern>
                                </relocation>
                            </relocations>
                            <filters>
                                <filter>
                                    <artifact>*:*</artifact>
                                    <excludes>
                                        <exclude>module-info.class</exclude>
                                        <exclude>META-INF/versions/**</exclude>
                                        <exclude>META-INF/*.SF</exclude>
                                        <exclude>META-INF/*.DSA</exclude>
                                        <exclude>META-INF/*.RSA</exclude>
                                    </excludes>
                                </filter>
                            </filters>
                        </configuration>
                    </execution>
                </executions>
            </plugin>
            <!-- Esecuzione locale: mvn test-compile exec:java, argomenti con -Dexec.args -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.1.1</version>
                <configuration>
                    <mainClass>it.datastage.json.LocalRunner</mainClass>
                    <classpathScope>test</classpathScope>
                    <arguments>
                        <argument>${runner.scenario}</argument>
                    </arguments>
                </configuration>
            </plugin>
        </plugins>
    </build>
</project>
```

`src/main/java/it/datastage/json/JsonFieldResolver.java`:

```java
package it.datastage.json;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import java.util.*;

/** Ricerca e serializzazione dei valori JSON. Nessuna dipendenza IBM: testabile con JUnit. */
public final class JsonFieldResolver {

    // Il contenuto del JSON non deve finire nei messaggi d'errore (reject, log).
    private static final ObjectMapper MAPPER = new ObjectMapper(JsonFactory.builder()
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION).build())
            .configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false) // 10.50 resta 10.50
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private JsonFieldResolver() { }

    /** Null o vuoto: nessun documento. JSON non valido: IllegalArgumentException su una riga. */
    public static JsonNode parse(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            return MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            JsonLocation at = e.getLocation();
            String reason = e.getOriginalMessage().replaceAll(" \\(start marker at \\[.*?\\]\\)", "");
            throw new IllegalArgumentException("JSON non valido: " + reason
                    + (at == null ? "" : " (riga " + at.getLineNr() + ", colonna " + at.getColumnNr() + ")"), e);
        }
    }

    /** Cerca la chiave livello per livello: vince il livello meno profondo.
     *  Prima il nome esatto; solo se non c'e', senza distinguere maiuscole/minuscole.
     *  Non entra negli array. Piu' occorrenze allo stesso livello = errore. */
    public static JsonNode find(Collection<JsonNode> documents, String key) {
        JsonNode exact = search(documents, key, false);
        return exact != null ? exact : search(documents, key, true);
    }

    private static JsonNode search(Collection<JsonNode> documents, String key, boolean ignoreCase) {
        List<JsonNode> level = new ArrayList<JsonNode>(documents);
        while (!level.isEmpty()) {
            List<JsonNode> found = new ArrayList<JsonNode>();
            List<JsonNode> next = new ArrayList<JsonNode>();
            for (JsonNode node : level) {
                Iterator<Map.Entry<String, JsonNode>> it = node.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    if (ignoreCase ? e.getKey().equalsIgnoreCase(key) : e.getKey().equals(key)) {
                        found.add(e.getValue());
                    }
                    if (e.getValue().isObject()) next.add(e.getValue());
                }
            }
            if (found.size() > 1) {
                throw new IllegalArgumentException("Chiave ambigua '" + key
                        + "': usare un percorso esplicito in JsonMapping");
            }
            if (found.size() == 1) return found.get(0);
            level = next;
        }
        return null;
    }

    /** Oggetti e array diventano JSON in formato stringa. */
    public static String asText(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return null;
        return n.isContainerNode() ? n.toString() : n.asText();
    }
}
```

`src/main/java/it/datastage/json/JsonTransformer.java`:

```java
package it.datastage.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.ibm.is.cc.javastage.api.Capabilities;
import com.ibm.is.cc.javastage.api.ColumnMetadata;
import com.ibm.is.cc.javastage.api.Configuration;
import com.ibm.is.cc.javastage.api.InputLink;
import com.ibm.is.cc.javastage.api.InputRecord;
import com.ibm.is.cc.javastage.api.Logger;
import com.ibm.is.cc.javastage.api.OutputLink;
import com.ibm.is.cc.javastage.api.OutputRecord;
import com.ibm.is.cc.javastage.api.Processor;
import com.ibm.is.cc.javastage.api.PropertyDefinition;
import com.ibm.is.cc.javastage.api.RejectRecord;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Java Integration stage: estrae valori da una o più colonne JSON.
 *
 * <p>Per ogni colonna del link di output, in ordine:</p>
 * <ol>
 *   <li>percorso esplicito nella proprietà di link {@code JsonMapping};</li>
 *   <li>colonna di input con lo stesso nome (copiata);</li>
 *   <li>chiave con lo stesso nome nei JSON indicati da {@code JsonColumns}.</li>
 * </ol>
 * Oggetti e array escono come JSON in formato stringa.
 */
public class JsonTransformer extends Processor {

    /** Oltre questa soglia i reject non sono più registrati uno per uno nel log. */
    static final int MAX_REJECT_WARNINGS = 10;

    private InputLink input;
    private OutputLink output;
    private OutputLink reject;
    private Set<String> inputNames;
    private List<String> jsonColumns;
    private Map<String, String[]> mapping; // colonna output (minuscolo) -> {colonna JSON, JSON Pointer}
    private List<String> errors = new ArrayList<String>();
    private int nodeNumber;
    private int nodeCount;

    private long rowsRead;
    private long rowsWritten;
    private long rowsRejected;

    @Override
    public Capabilities getCapabilities() {
        Capabilities c = new Capabilities();
        c.setMinimumInputLinkCount(1);
        c.setMaximumInputLinkCount(1);
        c.setMinimumOutputStreamLinkCount(1);
        c.setMaximumOutputStreamLinkCount(1);
        c.setMaximumRejectLinkCount(1);
        c.setIsWaveGenerator(false); // il default dell'API è true
        return c;
    }

    @Override
    public List<PropertyDefinition> getUserPropertyDefinitions() {
        List<PropertyDefinition> p = new ArrayList<PropertyDefinition>();
        p.add(new PropertyDefinition("JsonColumns", "", "Colonne JSON",
                "Colonne di input con JSON, separate da virgola", PropertyDefinition.Scope.STAGE));
        p.add(new PropertyDefinition("JsonMapping", "", "Percorsi espliciti",
                "Facoltativo: colOutput=colJson:/percorso;...", PropertyDefinition.Scope.OUTPUT_LINK_ONLY));
        return p;
    }

    /** Chiamato a design-time e a runtime: niente log, niente risorse esterne. */
    @Override
    public boolean validateConfiguration(Configuration cfg, boolean isRuntime) throws Exception {
        errors = new ArrayList<String>();
        input = cfg.getInputLink(0);
        output = cfg.getStreamOutputLink(0);
        reject = cfg.getRejectLinkCount() == 1 ? input.getAssociatedRejectLink() : null;
        nodeNumber = cfg.getNodeNumber();
        nodeCount = cfg.getNodeCount();

        // L'API confronta i nomi di colonna senza distinguere maiuscole e minuscole: qui lo stesso.
        inputNames = new HashSet<String>();
        for (ColumnMetadata c : input.getColumnMetadata()) inputNames.add(key(c.getName()));
        Set<String> outputNames = new HashSet<String>();
        for (ColumnMetadata c : output.getColumnMetadata()) outputNames.add(key(c.getName()));

        jsonColumns = new ArrayList<String>();
        for (String s : prop(cfg.getUserProperties(), "JsonColumns").split(",")) {
            String name = s.trim();
            if (name.isEmpty()) continue;
            jsonColumns.add(name);
            if (!inputNames.contains(key(name))) errors.add("JsonColumns: colonna di input inesistente: " + name);
        }
        if (jsonColumns.isEmpty()) errors.add("Valorizzare JsonColumns");

        mapping = new HashMap<String, String[]>();
        for (String s : prop(output.getUserProperties(), "JsonMapping").split(";")) {
            String rule = s.trim();
            if (rule.isEmpty()) continue;
            int eq = rule.indexOf('=');
            int colon = rule.indexOf(':', eq + 1);
            if (eq < 1 || colon < 0) { errors.add("JsonMapping: regola non valida: " + rule); continue; }
            String out = rule.substring(0, eq).trim();
            String src = rule.substring(eq + 1, colon).trim();
            String path = rule.substring(colon + 1).trim();
            if (!outputNames.contains(key(out))) errors.add("JsonMapping: colonna di output inesistente: " + out);
            if (!containsIgnoreCase(jsonColumns, src)) errors.add("JsonMapping: " + src + " non è in JsonColumns");
            if (!path.isEmpty() && !path.startsWith("/")) errors.add("JsonMapping: il percorso deve iniziare con /: " + rule);
            mapping.put(key(out), new String[] { src, path });
        }
        return errors.isEmpty();
    }

    private static String key(String columnName) {
        return columnName.toLowerCase(Locale.ROOT);
    }

    private static boolean containsIgnoreCase(List<String> names, String name) {
        for (String n : names) if (n.equalsIgnoreCase(name)) return true;
        return false;
    }

    private static String prop(Properties p, String name) {
        String v = p == null ? null : p.getProperty(name);
        return v == null ? "" : v;
    }

    @Override
    public List<String> getConfigurationErrors() { return errors; }

    @Override
    public void process() throws Exception {
        rowsRead = 0;
        rowsWritten = 0;
        rowsRejected = 0;
        // Un messaggio per player: con 4 nodi compare 4 volte nel log.
        Logger.information("Avvio nodo " + (nodeNumber + 1) + "/" + nodeCount
                + ": colonne JSON " + jsonColumns + ", " + output.getColumnCount()
                + " colonne di output, " + mapping.size() + " percorsi espliciti, reject link "
                + (reject != null ? "presente" : "assente"));

        InputRecord row;
        while ((row = input.readRecord()) != null) {
            rowsRead++;
            OutputRecord out = output.getOutputRecord();
            try {
                fill(row, out);
            } catch (IllegalArgumentException e) {
                if (reject == null) {
                    Logger.warning("Riga " + rowsRead + " non valida e reject link assente: il job si interrompe");
                    throw e; // mai scartare righe in silenzio
                }
                rejectRow(row, e.getMessage());
                continue;
            }
            output.writeRecord(out);
            rowsWritten++;
        }

        String summary = "Fine nodo " + (nodeNumber + 1) + "/" + nodeCount + ": lette " + rowsRead
                + ", scritte " + rowsWritten + ", scartate " + rowsRejected;
        if (rowsRejected > 0) Logger.warning(summary);
        else Logger.information(summary);
    }

    private void rejectRow(InputRecord row, String reason) {
        rowsRejected++;
        if (rowsRejected <= MAX_REJECT_WARNINGS) {
            Logger.warning("Riga " + rowsRead + " scartata: " + reason);
            if (rowsRejected == MAX_REJECT_WARNINGS) {
                Logger.warning("Raggiunti " + MAX_REJECT_WARNINGS
                        + " reject: i successivi sono solo sul reject link");
            }
        }
        RejectRecord r = reject.getRejectRecord(row);
        r.setErrorCode(1);
        r.setErrorText(String.valueOf(reason));
        reject.writeRecord(r);
    }

    private void fill(InputRecord row, OutputRecord out) {
        Map<String, JsonNode> docs = new LinkedHashMap<String, JsonNode>();
        for (String c : jsonColumns) {
            JsonNode doc = JsonFieldResolver.parse((String) row.getValue(c));
            if (doc != null) docs.put(c, doc);
        }
        // Il debug costa: costruire il messaggio solo se è attivo.
        boolean debug = Logger.isDebugEnabled();
        StringBuilder trace = debug ? new StringBuilder("Riga ").append(rowsRead).append(':') : null;

        for (ColumnMetadata col : output.getColumnMetadata()) {
            String name = col.getName();
            Object value;
            String source;
            String[] m = mapping.get(key(name));
            if (m != null) {                              // 1. percorso esplicito
                JsonNode doc = document(docs, m[0]);
                value = convert(doc == null ? null : doc.at(m[1]), col);
                source = m[0] + ":" + m[1];
            } else if (inputNames.contains(key(name))) {       // 2. colonna di input omonima
                value = row.getValue(name);
                source = "input";
            } else {                                      // 3. ricerca della chiave
                value = convert(JsonFieldResolver.find(docs.values(), name), col);
                source = "ricerca";
            }
            if (value == null && !col.isNullable()) {
                throw new IllegalArgumentException("Valore assente per la colonna NOT NULL " + name);
            }
            out.setValue(name, value);
            // Nel log solo da dove arriva il valore, non il valore: può essere un dato personale.
            if (debug) trace.append(' ').append(name).append('<').append(source).append(value == null ? "(null)" : "");
        }
        if (debug) Logger.debug(trace.toString());
    }

    private static JsonNode document(Map<String, JsonNode> docs, String column) {
        for (Map.Entry<String, JsonNode> e : docs.entrySet()) {
            if (e.getKey().equalsIgnoreCase(column)) return e.getValue();
        }
        return null;
    }

    /** Il tipo Java deve essere quello che lo stage si aspetta per il tipo SQL (ColumnMetadata.getType()). */
    private static Object convert(JsonNode node, ColumnMetadata col) {
        String s = JsonFieldResolver.asText(node);
        if (s == null) return null;
        try {
            switch (col.getSQLType()) {
                case ColumnMetadata.SQL_TYPE_CHAR:
                case ColumnMetadata.SQL_TYPE_VARCHAR:
                case ColumnMetadata.SQL_TYPE_LONGVARCHAR:
                case ColumnMetadata.SQL_TYPE_WCHAR:
                case ColumnMetadata.SQL_TYPE_WVARCHAR:
                case ColumnMetadata.SQL_TYPE_WLONGVARCHAR: return s;
                case ColumnMetadata.SQL_TYPE_TINYINT:  return Short.valueOf(s);
                case ColumnMetadata.SQL_TYPE_SMALLINT: return Integer.valueOf(s);
                case ColumnMetadata.SQL_TYPE_BIT:
                    return node.isBoolean() ? Integer.valueOf(node.booleanValue() ? 1 : 0) : Integer.valueOf(s);
                case ColumnMetadata.SQL_TYPE_INTEGER:  return Long.valueOf(s);
                case ColumnMetadata.SQL_TYPE_BIGINT:   return new BigInteger(s);
                case ColumnMetadata.SQL_TYPE_DECIMAL:
                case ColumnMetadata.SQL_TYPE_NUMERIC:  return new BigDecimal(s);
                case ColumnMetadata.SQL_TYPE_REAL:
                case ColumnMetadata.SQL_TYPE_FLOAT:    return Float.valueOf(s);
                case ColumnMetadata.SQL_TYPE_DOUBLE:   return Double.valueOf(s);
                case ColumnMetadata.SQL_TYPE_DATE:     return java.sql.Date.valueOf(s);
                case ColumnMetadata.SQL_TYPE_TIME:     return java.sql.Time.valueOf(s);
                case ColumnMetadata.SQL_TYPE_TIMESTAMP:return java.sql.Timestamp.valueOf(s.replace('T', ' '));
                default: throw new IllegalArgumentException("tipo SQL non gestito: " + typeName(col));
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Colonna " + col.getName() + ": valore '" + s
                    + "' non convertibile in " + typeName(col) + formatHint(col), e);
        }
    }

    /** getSQLTypeName() può essere null (per esempio fuori da DataStage). */
    private static String typeName(ColumnMetadata col) {
        String name = col.getSQLTypeName();
        return name != null ? name : "tipo SQL " + col.getSQLType();
    }

    private static String formatHint(ColumnMetadata col) {
        switch (col.getSQLType()) {
            case ColumnMetadata.SQL_TYPE_DATE: return " (formato atteso yyyy-MM-dd)";
            case ColumnMetadata.SQL_TYPE_TIME: return " (formato atteso HH:mm:ss)";
            case ColumnMetadata.SQL_TYPE_TIMESTAMP: return " (formato atteso yyyy-MM-dd HH:mm:ss[.f])";
            default: return "";
        }
    }
}
```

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
log e soglia dei reject. Il JAR prodotto
è bytecode Java 8 e non contiene classi IBM né mock.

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
| Decimali letti come `double` | `USE_BIG_DECIMAL_FOR_FLOATS` e `withExactBigDecimals` |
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
fornisce già pronte e riutilizzabili con qualsiasi `Processor`:

```java
MockInputLink in = new MockInputLink(Arrays.asList(
        SqlTypes.column("id", "Integer", false, 0),
        SqlTypes.column("payload", "LongVarChar")), null);
in.addRow(1L, "{\"utente\":{\"nome\":\"Mario\"}}");

MockOutputLink out = new MockOutputLink(Arrays.asList(
        SqlTypes.column("id", "Integer", false, 0),
        SqlTypes.column("nome", "VarChar")), null);
MockOutputLink rej = MockOutputLink.rejectFor(in);

Properties stage = new Properties();
stage.setProperty("JsonColumns", "payload");
MockConfiguration cfg = new MockConfiguration(stage).addInput(in).addOutput(out).addReject(rej, in);

StageRunner.run(new JsonTransformer(), cfg);   // capabilities, validate, initialize, process, terminate
out.written();                                  // [{id=1, nome=Mario}]
```

I mock seguono i comportamenti documentati dell'API (capitolo 5): nomi di
colonna senza distinzione di maiuscole, `IllegalArgumentException` in
`setValue` per colonna inesistente o null su NOT NULL, `ClassCastException` in
`writeRecord` per tipo sbagliato, `null` da `getRejectRecord` su un link
normale. In più segnalano le stringhe più lunghe della colonna.

Non riproducono RCP, parallelismo, modalità JavaBean, il trasferimento
automatico delle colonne non valorizzate né le conversioni reali: il collaudo
finale resta su DataStage.

### Formato degli scenari

Uno scenario descrive un job: colonne e righe di input, colonne di output,
proprietà custom e presenza del reject link.

- `tipo`: Char, VarChar, LongVarChar, NChar, NVarChar, LongNVarChar, TinyInt,
  SmallInt, Integer, BigInt, Bit, Decimal, Numeric, Real, Float, Double, Date,
  Time, Timestamp, Binary, VarBinary, LongVarBinary. Default VarChar.
- `nullable`: default `true`. `lunghezza`: facoltativa, attiva l'avviso di
  troncamento.
- Un valore di input scritto come oggetto o array viene passato come testo
  JSON; un JSON malformato va scritto come stringa.
- `reject: false` simula un job senza reject link.

`src/test/resources/scenari/esempio-utente.json`:

```json
{
  "descrizione": "Esempio della richiesta: chiavi annidate, oggetto come stringa, JSON malformato, data in formato errato, colonna utente volutamente corta (avviso di lunghezza)",
  "proprietaStage": { "JsonColumns": "payload" },
  "reject": true,
  "input": {
    "colonne": [
      { "nome": "id", "tipo": "Integer", "nullable": false },
      { "nome": "payload", "tipo": "LongVarChar" }
    ],
    "righe": [
      { "id": 1, "payload": { "utente": { "nome": "Mario", "cognome": "Rossi" }, "matricola": "ID01", "data_aggiornamento": "2026-11-30" } },
      { "id": 2, "payload": { "utente": { "nome": "Anna", "cognome": "Bianchi" }, "matricola": "ID02" } },
      { "id": 3, "payload": "{ \"utente\": { \"nome\": \"Mario, \"cognome\": \"Rossi\" } }" },
      { "id": 4, "payload": { "utente": { "nome": "Luca" }, "matricola": "ID04", "data_aggiornamento": "30/11/2026" } }
    ]
  },
  "output": {
    "proprieta": { "JsonMapping": "" },
    "colonne": [
      { "nome": "id", "tipo": "Integer", "nullable": false },
      { "nome": "nome", "tipo": "VarChar", "lunghezza": 50 },
      { "nome": "cognome", "tipo": "VarChar", "lunghezza": 50 },
      { "nome": "matricola", "tipo": "VarChar", "lunghezza": 10 },
      { "nome": "data_Aggiornamento", "tipo": "Date" },
      { "nome": "utente", "tipo": "VarChar", "lunghezza": 30 }
    ]
  }
}
```

`src/test/resources/scenari/due-json.json`:

```json
{
  "descrizione": "Due colonne JSON, percorsi espliciti per una chiave presente in entrambe",
  "proprietaStage": { "JsonColumns": "anagrafica,ordine" },
  "reject": true,
  "input": {
    "colonne": [
      { "nome": "anagrafica", "tipo": "LongVarChar" },
      { "nome": "ordine", "tipo": "LongVarChar" }
    ],
    "righe": [
      {
        "anagrafica": { "id": "C01", "cliente": { "nome": "Mario" } },
        "ordine": { "id": "O-77", "totale": 120.50, "righe": [ { "codice": "A1", "qta": 2 } ] }
      }
    ]
  },
  "output": {
    "proprieta": { "JsonMapping": "id_cliente=anagrafica:/id;id_ordine=ordine:/id;primo_codice=ordine:/righe/0/codice" },
    "colonne": [
      { "nome": "id_cliente", "tipo": "VarChar" },
      { "nome": "id_ordine", "tipo": "VarChar" },
      { "nome": "nome", "tipo": "VarChar" },
      { "nome": "totale", "tipo": "Decimal" },
      { "nome": "primo_codice", "tipo": "VarChar" },
      { "nome": "righe", "tipo": "VarChar" }
    ]
  }
}
```

Output di `mvn test-compile exec:java` (log su stderr, tabelle su stdout):

```text
INFO  IIS-CONN-JAVA-00012 Avvio nodo 1/1: colonne JSON [payload], 6 colonne di output, 0 percorsi espliciti, reject link presente
WARN  IIS-CONN-JAVA-00013 Riga 3 scartata: JSON non valido: Unexpected character ('c' (code 99)): was expecting comma to separate Object entries (riga 1, colonna 33)
WARN  IIS-CONN-JAVA-00013 Riga 4 scartata: Colonna data_Aggiornamento: valore '30/11/2026' non convertibile in tipo SQL 9 (formato atteso yyyy-MM-dd)
WARN  IIS-CONN-JAVA-00013 Fine nodo 1/1: lette 4, scritte 2, scartate 2

OUTPUT (2 righe)
id | nome  | cognome | matricola | data_Aggiornamento | utente
1  | Mario | Rossi   | ID01      | 2026-11-30         | {"nome":"Mario","cognome":"Rossi"}
2  | Anna  | Bianchi | ID02      | (null)             | {"nome":"Anna","cognome":"Bianchi"}

REJECT (2 righe)
id | payload                                                      | ERRORTEXT                                                    | ERRORCODE
3  | { "utente": { "nome": "Mario, "cognome": "Rossi" } }         | JSON non valido: Unexpected character ('c' (code 99)): wa... | 1
4  | {"utente":{"nome":"Luca"},"matricola":"ID04","data_aggior... | Colonna data_Aggiornamento: valore '30/11/2026' non conve... | 1
AVVISO MOCK: riga 1: 'utente' lunga 34, colonna di 30 caratteri (su DataStage: troncamento o errore)
AVVISO MOCK: riga 2: 'utente' lunga 35, colonna di 30 caratteri (su DataStage: troncamento o errore)
```

Fuori da DataStage `getSQLTypeName()` restituisce null, per questo il
messaggio dice "tipo SQL 9" invece di "Date".

### Codice dei mock

`src/test/java/it/datastage/json/mock/SqlTypes.java`:

```java
package it.datastage.json.mock;

import com.ibm.is.cc.javastage.api.ColumnMetadata;
import com.ibm.is.cc.javastage.api.ColumnMetadataImpl;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Tipi SQL di DataStage e tipo Java che lo stage si aspetta (tabella IBM "Data types").
 */
public final class SqlTypes {

    private static final Map<String, Integer> CODES = new LinkedHashMap<String, Integer>();
    static {
        CODES.put("char", ColumnMetadata.SQL_TYPE_CHAR);
        CODES.put("varchar", ColumnMetadata.SQL_TYPE_VARCHAR);
        CODES.put("longvarchar", ColumnMetadata.SQL_TYPE_LONGVARCHAR);
        CODES.put("nchar", ColumnMetadata.SQL_TYPE_WCHAR);
        CODES.put("nvarchar", ColumnMetadata.SQL_TYPE_WVARCHAR);
        CODES.put("longnvarchar", ColumnMetadata.SQL_TYPE_WLONGVARCHAR);
        CODES.put("tinyint", ColumnMetadata.SQL_TYPE_TINYINT);
        CODES.put("smallint", ColumnMetadata.SQL_TYPE_SMALLINT);
        CODES.put("integer", ColumnMetadata.SQL_TYPE_INTEGER);
        CODES.put("bigint", ColumnMetadata.SQL_TYPE_BIGINT);
        CODES.put("bit", ColumnMetadata.SQL_TYPE_BIT);
        CODES.put("decimal", ColumnMetadata.SQL_TYPE_DECIMAL);
        CODES.put("numeric", ColumnMetadata.SQL_TYPE_NUMERIC);
        CODES.put("real", ColumnMetadata.SQL_TYPE_REAL);
        CODES.put("float", ColumnMetadata.SQL_TYPE_FLOAT);
        CODES.put("double", ColumnMetadata.SQL_TYPE_DOUBLE);
        CODES.put("date", ColumnMetadata.SQL_TYPE_DATE);
        CODES.put("time", ColumnMetadata.SQL_TYPE_TIME);
        CODES.put("timestamp", ColumnMetadata.SQL_TYPE_TIMESTAMP);
        CODES.put("binary", ColumnMetadata.SQL_TYPE_BINARY);
        CODES.put("varbinary", ColumnMetadata.SQL_TYPE_VARBINARY);
        CODES.put("longvarbinary", ColumnMetadata.SQL_TYPE_LONGVARBINARY);
    }

    private SqlTypes() { }

    /** Colonna come la vedrebbe il Processor. {@code length} &lt;= 0: non indicata. */
    public static ColumnMetadata column(String name, String type, boolean nullable, int length) {
        Integer code = CODES.get(type.toLowerCase(Locale.ROOT));
        if (code == null) {
            throw new IllegalArgumentException("Tipo '" + type + "' sconosciuto. Validi: " + CODES.keySet());
        }
        ColumnMetadataImpl c = new ColumnMetadataImpl(name, code);
        c.setNullable(nullable);
        if (length > 0) c.setPrecision(length);
        c.setUnicode(code == ColumnMetadata.SQL_TYPE_WCHAR || code == ColumnMetadata.SQL_TYPE_WVARCHAR
                || code == ColumnMetadata.SQL_TYPE_WLONGVARCHAR);
        return c;
    }

    public static ColumnMetadata column(String name, String type) {
        return column(name, type, true, 0);
    }

    public static String name(int code) {
        for (Map.Entry<String, Integer> e : CODES.entrySet()) {
            if (e.getValue() == code) return e.getKey();
        }
        return String.valueOf(code);
    }

    /** Tipo Java atteso da setValue per il tipo SQL indicato. */
    public static Class<?> javaType(int code) {
        switch (code) {
            case ColumnMetadata.SQL_TYPE_CHAR:
            case ColumnMetadata.SQL_TYPE_VARCHAR:
            case ColumnMetadata.SQL_TYPE_LONGVARCHAR:
            case ColumnMetadata.SQL_TYPE_WCHAR:
            case ColumnMetadata.SQL_TYPE_WVARCHAR:
            case ColumnMetadata.SQL_TYPE_WLONGVARCHAR: return String.class;
            case ColumnMetadata.SQL_TYPE_TINYINT: return Short.class;
            case ColumnMetadata.SQL_TYPE_SMALLINT:
            case ColumnMetadata.SQL_TYPE_BIT: return Integer.class;
            case ColumnMetadata.SQL_TYPE_INTEGER: return Long.class;
            case ColumnMetadata.SQL_TYPE_BIGINT: return BigInteger.class;
            case ColumnMetadata.SQL_TYPE_DECIMAL:
            case ColumnMetadata.SQL_TYPE_NUMERIC: return BigDecimal.class;
            case ColumnMetadata.SQL_TYPE_REAL:
            case ColumnMetadata.SQL_TYPE_FLOAT: return Float.class;
            case ColumnMetadata.SQL_TYPE_DOUBLE: return Double.class;
            case ColumnMetadata.SQL_TYPE_DATE: return java.sql.Date.class;
            case ColumnMetadata.SQL_TYPE_TIME: return java.sql.Time.class;
            case ColumnMetadata.SQL_TYPE_TIMESTAMP: return java.sql.Timestamp.class;
            default: return byte[].class;
        }
    }

    /** Converte un valore di prova (testo o numero) nel tipo Java della colonna. */
    public static Object fromPlain(Object v, ColumnMetadata col) {
        if (v == null) return null;
        String s = v.toString();
        Class<?> t = javaType(col.getSQLType());
        if (t == String.class) return s;
        if (t == Short.class) return Short.valueOf(s);
        if (t == Integer.class) return Integer.valueOf(s);
        if (t == Long.class) return Long.valueOf(s);
        if (t == BigInteger.class) return new BigInteger(s);
        if (t == BigDecimal.class) return new BigDecimal(s);
        if (t == Float.class) return Float.valueOf(s);
        if (t == Double.class) return Double.valueOf(s);
        if (t == java.sql.Date.class) return java.sql.Date.valueOf(s);
        if (t == java.sql.Time.class) return java.sql.Time.valueOf(s);
        if (t == java.sql.Timestamp.class) return java.sql.Timestamp.valueOf(s.replace('T', ' '));
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
```

`src/test/java/it/datastage/json/mock/MockLink.java`:

```java
package it.datastage.json.mock;

import com.ibm.is.cc.javastage.api.ColumnMetadata;
import com.ibm.is.cc.javastage.api.Link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/** Parte comune dei link simulati: colonne e proprietà custom. */
public abstract class MockLink implements Link {

    private final LinkType type;
    private final int index;
    private final List<ColumnMetadata> columns;
    private final Properties properties;

    protected MockLink(LinkType type, int index, List<ColumnMetadata> columns, Properties properties) {
        this.type = type;
        this.index = index;
        this.columns = Collections.unmodifiableList(new ArrayList<ColumnMetadata>(columns));
        this.properties = properties == null ? new Properties() : properties;
    }

    @Override public LinkType getLinkType() { return type; }
    @Override public int getLinkIndex() { return index; }
    @Override public int getColumnCount() { return columns.size(); }
    @Override public List<ColumnMetadata> getColumnMetadata() { return columns; }
    @Override public ColumnMetadata getColumn(int i) { return columns.get(i); }
    @Override public Properties getUserProperties() { return properties; }

    /** Come l'API: nome senza distinzione tra maiuscole e minuscole, null se assente. */
    @Override
    public ColumnMetadata getColumn(String name) {
        if (name == null) throw new IllegalArgumentException("[mock] nome colonna null");
        for (ColumnMetadata c : columns) {
            if (c.getName().equalsIgnoreCase(name)) return c;
        }
        return null;
    }

    /** Colonne di questo link che l'altro link non ha. */
    @Override
    public List<ColumnMetadata> subtractColumnList(Link other) {
        List<ColumnMetadata> result = new ArrayList<ColumnMetadata>();
        for (ColumnMetadata c : columns) {
            if (other.getColumn(c.getName()) == null) result.add(c);
        }
        return result;
    }

    /** Come in DataStage, un nome inesistente è un errore di programmazione. */
    ColumnMetadata require(String name) {
        ColumnMetadata c = getColumn(name);
        if (c == null) {
            throw new IllegalArgumentException("[mock] colonna '" + name + "' inesistente sul link "
                    + type + " " + index + "; colonne: " + names());
        }
        return c;
    }

    List<String> names() {
        List<String> n = new ArrayList<String>();
        for (ColumnMetadata c : columns) n.add(c.getName());
        return n;
    }
}
```

`src/test/java/it/datastage/json/mock/MockInputLink.java`:

```java
package it.datastage.json.mock;

import com.ibm.is.cc.javastage.api.ColumnMetadata;
import com.ibm.is.cc.javastage.api.InputLink;
import com.ibm.is.cc.javastage.api.InputRecord;
import com.ibm.is.cc.javastage.api.OutputLink;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Link di input: restituisce le righe preparate, poi null (fine dati). */
public class MockInputLink extends MockLink implements InputLink {

    private final List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
    private Iterator<Map<String, Object>> cursor;
    private OutputLink rejectLink;

    public MockInputLink(List<ColumnMetadata> columns, Properties properties) {
        super(LinkType.INPUT, 0, columns, properties);
    }

    /** Aggiunge una riga: nome colonna -> valore, già nel tipo Java della colonna. */
    public MockInputLink addRow(Map<String, Object> values) {
        Map<String, Object> byName = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, Object> e : values.entrySet()) byName.put(require(e.getKey()).getName(), e.getValue());
        Map<String, Object> row = new LinkedHashMap<String, Object>();
        for (ColumnMetadata c : getColumnMetadata()) {
            Object v = byName.get(c.getName());
            MockOutputRecord.checkValue(c, v, "input");
            row.put(c.getName(), v);
        }
        rows.add(row);
        return this;
    }

    /** Comodità: valori nell'ordine delle colonne. */
    public MockInputLink addRow(Object... values) {
        if (values.length != getColumnCount()) {
            throw new IllegalArgumentException("[mock] attesi " + getColumnCount() + " valori");
        }
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < values.length; i++) m.put(getColumn(i).getName(), values[i]);
        return addRow(m);
    }

    public List<Map<String, Object>> rows() { return rows; }

    void setRejectLink(OutputLink link) { this.rejectLink = link; }

    @Override
    public InputRecord readRecord() {
        if (cursor == null) cursor = rows.iterator();
        return cursor.hasNext() ? new MockInputRecord(this, cursor.next()) : null;
    }

    @Override
    public OutputLink getAssociatedRejectLink() { return rejectLink; }

    /** Riga letta dal link di input. */
    static final class MockInputRecord implements InputRecord {
        private final MockInputLink link;
        private final Map<String, Object> values;

        MockInputRecord(MockInputLink link, Map<String, Object> values) {
            this.link = link;
            this.values = values;
        }

        @Override public Object getValue(String name) { return values.get(link.require(name).getName()); }
        @Override public Object getValue(int i) { return values.get(link.getColumn(i).getName()); }

        @Override
        public Object getObject() {
            throw new UnsupportedOperationException("[mock] modalità JavaBean non simulata");
        }

        Map<String, Object> values() { return values; }
    }
}
```

`src/test/java/it/datastage/json/mock/MockOutputRecord.java`:

```java
package it.datastage.json.mock;

import com.ibm.is.cc.javastage.api.ColumnMetadata;
import com.ibm.is.cc.javastage.api.InputRecord;
import com.ibm.is.cc.javastage.api.OutputLink;
import com.ibm.is.cc.javastage.api.OutputRecord;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Record di output che si comporta come descritto nella Javadoc dell'API:
 * nome di colonna senza distinzione di maiuscole, IllegalArgumentException subito
 * per colonna inesistente o null su colonna NOT NULL, ClassCastException in
 * OutputLink.writeRecord se il tipo Java non è quello della colonna.
 */
public class MockOutputRecord implements OutputRecord {

    private final MockOutputLink link;
    private final Map<String, Object> values = new LinkedHashMap<String, Object>();

    MockOutputRecord(MockOutputLink link) {
        this.link = link;
        for (ColumnMetadata c : link.getColumnMetadata()) values.put(c.getName(), null);
    }

    @Override
    public void setValue(String name, Object value) {
        ColumnMetadata c = link.require(name);
        if (value == null && !c.isNullable()) {
            throw new IllegalArgumentException("[mock] null nella colonna NOT NULL '" + c.getName() + "'");
        }
        values.put(c.getName(), value);
    }

    @Override public void setValue(int i, Object value) { setValue(link.getColumn(i).getName(), value); }

    @Override
    public void setValueAsString(String name, String value) {
        ColumnMetadata c = link.require(name);
        values.put(c.getName(), SqlTypes.fromPlain(value, c));
    }

    @Override public void setValueAsString(int i, String value) { setValueAsString(link.getColumn(i).getName(), value); }

    @Override
    public void copyColumnsFromInputRecord(InputRecord input) {
        Map<String, Object> in = ((MockInputLink.MockInputRecord) input).values();
        for (Map.Entry<String, Object> e : in.entrySet()) {
            if (values.containsKey(e.getKey())) values.put(e.getKey(), e.getValue());
        }
    }

    @Override
    public void putObject(Object bean) {
        throw new UnsupportedOperationException("[mock] modalità JavaBean non simulata");
    }

    @Override public OutputLink getOfLink() { return link; }

    Map<String, Object> values() { return values; }

    /** Controllo del tipo secondo ColumnMetadata.getType(). */
    static void checkValue(ColumnMetadata c, Object value, String side) {
        if (value == null) return;
        Class<?> expected = SqlTypes.javaType(c.getSQLType());
        if (!expected.isInstance(value)) {
            throw new ClassCastException("[mock] colonna " + side + " '" + c.getName() + "' ("
                    + SqlTypes.name(c.getSQLType()) + "): atteso " + expected.getSimpleName()
                    + ", ricevuto " + value.getClass().getSimpleName());
        }
    }
}
```

`src/test/java/it/datastage/json/mock/MockOutputLink.java`:

```java
package it.datastage.json.mock;

import com.ibm.is.cc.javastage.api.ColumnMetadata;
import com.ibm.is.cc.javastage.api.InputRecord;
import com.ibm.is.cc.javastage.api.OutputLink;
import com.ibm.is.cc.javastage.api.OutputRecord;
import com.ibm.is.cc.javastage.api.RejectRecord;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Link di output o di reject: raccoglie le righe scritte per poterle verificare. */
public class MockOutputLink extends MockLink implements OutputLink {

    private final List<Map<String, Object>> written = new ArrayList<Map<String, Object>>();
    private final List<String> warnings = new ArrayList<String>();
    private int waveMarkers;

    public MockOutputLink(List<ColumnMetadata> columns, Properties properties) {
        this(LinkType.OUTPUT, 0, columns, properties);
    }

    MockOutputLink(LinkType type, int index, List<ColumnMetadata> columns, Properties properties) {
        super(type, index, columns, properties);
    }

    /** Link di reject: le colonne del link di input più ERRORTEXT ed ERRORCODE. */
    public static MockOutputLink rejectFor(MockInputLink input) {
        return new MockOutputLink(LinkType.REJECT, 1, input.getColumnMetadata(), null);
    }

    /** Un record nuovo e vuoto a ogni chiamata; null su un link di reject. */
    @Override
    public OutputRecord getOutputRecord() {
        return getLinkType() == LinkType.REJECT ? null : new MockOutputRecord(this);
    }

    @Override
    public OutputRecord getOutputRecord(InputRecord input) {
        if (input == null) throw new IllegalArgumentException("[mock] input null");
        OutputRecord r = getOutputRecord();
        if (r != null) r.copyColumnsFromInputRecord(input);
        return r;
    }

    /** Null su un link non di reject, come l'API. */
    @Override
    public RejectRecord getRejectRecord(InputRecord input) {
        if (input == null) throw new IllegalArgumentException("[mock] input null");
        if (getLinkType() != LinkType.REJECT) return null;
        return new MockRejectRecord(this, ((MockInputLink.MockInputRecord) input).values());
    }

    @Override
    public void writeRecord(OutputRecord record) {
        if (record == null) return;
        if (record.getOfLink() != this) {
            throw new IllegalArgumentException("[mock] record creato per un altro link");
        }
        Map<String, Object> values = ((MockOutputRecord) record).values();
        for (ColumnMetadata c : getColumnMetadata()) {
            Object v = values.get(c.getName());
            MockOutputRecord.checkValue(c, v, "output");
            if (v instanceof String && c.getPrecision() > 0 && ((String) v).length() > c.getPrecision()) {
                warnings.add("riga " + (written.size() + 1) + ": '" + c.getName() + "' lunga "
                        + ((String) v).length() + ", colonna di " + c.getPrecision()
                        + " caratteri (su DataStage: troncamento o errore)");
            }
        }
        written.add(new LinkedHashMap<String, Object>(values));
    }

    @Override
    public void writeRecord(RejectRecord record) {
        if (record == null) return;
        MockRejectRecord r = (MockRejectRecord) record;
        Map<String, Object> row = new LinkedHashMap<String, Object>(r.values());
        row.put("ERRORTEXT", r.errorText());
        row.put("ERRORCODE", r.errorCode());
        written.add(row);
    }

    @Override public void writeWaveMarker() { waveMarkers++; }
    @Override public boolean isRcpEnabled() { return false; }

    /** Righe scritte, nell'ordine. */
    public List<Map<String, Object>> written() { return Collections.unmodifiableList(written); }

    /** Avvisi del mock, per esempio stringhe più lunghe della colonna. */
    public List<String> warnings() { return Collections.unmodifiableList(warnings); }

    public int waveMarkers() { return waveMarkers; }

    /** Riga di reject: valori dell'input più motivo e codice. */
    static final class MockRejectRecord implements RejectRecord {
        private final MockOutputLink link;
        private final Map<String, Object> values;
        private String errorText;
        private Integer errorCode;

        MockRejectRecord(MockOutputLink link, Map<String, Object> values) {
            this.link = link;
            this.values = values;
        }

        @Override public void setErrorText(String text) { this.errorText = text; }
        @Override public void setErrorCode(int code) { this.errorCode = code; }
        @Override public OutputLink getOfLink() { return link; }

        Map<String, Object> values() { return values; }
        String errorText() { return errorText; }
        Integer errorCode() { return errorCode; }
    }
}
```

`src/test/java/it/datastage/json/mock/MockConfiguration.java`:

```java
package it.datastage.json.mock;

import com.ibm.is.cc.javastage.api.Configuration;
import com.ibm.is.cc.javastage.api.DataChannel;
import com.ibm.is.cc.javastage.api.InputLink;
import com.ibm.is.cc.javastage.api.Link;
import com.ibm.is.cc.javastage.api.OutputLink;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/** Configurazione dello stage: link, proprietà di stage e nodo corrente. */
public class MockConfiguration implements Configuration {

    private final List<InputLink> inputs = new ArrayList<InputLink>();
    private final List<OutputLink> streams = new ArrayList<OutputLink>();
    private final List<OutputLink> rejects = new ArrayList<OutputLink>();
    private final Properties stageProperties;
    private int nodeNumber = 0;
    private int nodeCount = 1;

    public MockConfiguration(Properties stageProperties) {
        this.stageProperties = stageProperties == null ? new Properties() : stageProperties;
    }

    public MockConfiguration addInput(MockInputLink link) { inputs.add(link); return this; }
    public MockConfiguration addOutput(MockOutputLink link) { streams.add(link); return this; }

    /** Il reject è associato all'input, come in DataStage. */
    public MockConfiguration addReject(MockOutputLink reject, MockInputLink input) {
        rejects.add(reject);
        input.setRejectLink(reject);
        return this;
    }

    /** Per simulare un player diverso dal primo (numerazione da 0). */
    public MockConfiguration node(int number, int count) {
        this.nodeNumber = number;
        this.nodeCount = count;
        return this;
    }

    @Override
    public Properties getRuntimeEnvironment() {
        Properties p = new Properties();
        p.setProperty(JOB_NAME_KEY, "LocalJob");
        p.setProperty(STAGE_NAME_KEY, "JsonExtractor");
        p.setProperty(PROJECT_NAME_KEY, "local");
        p.setProperty(ENGINE_NAME_KEY, ENGINE_NAME_PARALLEL);
        return p;
    }

    @Override
    public List<Link> getLinks() {
        List<Link> all = new ArrayList<Link>(inputs);
        all.addAll(getOutputLinks());
        return all;
    }

    @Override public List<InputLink> getInputLinks() { return Collections.unmodifiableList(inputs); }

    /** Stream prima dei reject. */
    @Override
    public List<OutputLink> getOutputLinks() {
        List<OutputLink> all = new ArrayList<OutputLink>(streams);
        all.addAll(rejects);
        return all;
    }

    @Override public int getInputLinkCount() { return inputs.size(); }
    @Override public int getOutputLinkCount() { return streams.size() + rejects.size(); }
    @Override public int getStreamOutputLinkCount() { return streams.size(); }
    @Override public int getRejectLinkCount() { return rejects.size(); }
    @Override public InputLink getInputLink(int i) { return inputs.get(i); }
    @Override public OutputLink getOutputLink(int i) { return getOutputLinks().get(i); }
    @Override public OutputLink getStreamOutputLink(int i) { return streams.get(i); }
    @Override public Properties getUserProperties() { return stageProperties; }
    @Override public int getNodeNumber() { return nodeNumber; }
    @Override public int getNodeCount() { return nodeCount; }
    @Override public SparseLookupMode getSparseLookupMode() { return SparseLookupMode.NOT_SPARSE; }

    @Override
    public DataChannel getDataChannel() {
        throw new UnsupportedOperationException("[mock] DataChannel non simulato");
    }
}
```

`src/test/java/it/datastage/json/mock/StageRunner.java`:

```java
package it.datastage.json.mock;

import com.ibm.is.cc.javastage.api.Capabilities;
import com.ibm.is.cc.javastage.api.Processor;

import java.util.ArrayList;
import java.util.List;

/**
 * Esegue un Processor nella sequenza usata dallo stage:
 * capacità, validazione design-time e runtime, initialize, process, terminate.
 */
public final class StageRunner {

    private StageRunner() { }

    public static void run(Processor processor, MockConfiguration cfg) throws Exception {
        checkCapabilities(processor.getCapabilities(), cfg);

        // A design-time (Designer) e poi a runtime: la classe deve reggere entrambe le chiamate.
        if (!processor.validateConfiguration(cfg, false) || !processor.validateConfiguration(cfg, true)) {
            List<String> errors = processor.getConfigurationErrors();
            throw new InvalidConfigurationException(errors == null ? new ArrayList<String>() : errors);
        }

        processor.initialize();
        boolean failed = true;
        try {
            processor.process();
            failed = false;
        } finally {
            processor.terminate(failed);
        }
    }

    private static void checkCapabilities(Capabilities c, MockConfiguration cfg) {
        if (c == null) return;
        check("input", cfg.getInputLinkCount(), c.getMinimumInputLinkCount(), c.getMaximumInputLinkCount());
        check("output", cfg.getStreamOutputLinkCount(), c.getMinimumOutputStreamLinkCount(),
                c.getMaximumOutputStreamLinkCount());
        check("reject", cfg.getRejectLinkCount(), c.getMinimumRejectLinkCount(), c.getMaximumRejectLinkCount());
    }

    private static void check(String kind, int actual, int min, int max) {
        if (actual < min || (max >= 0 && actual > max)) {
            throw new IllegalStateException("[mock] link di " + kind + ": " + actual
                    + ", ammessi da " + min + " a " + (max < 0 ? "illimitati" : String.valueOf(max)));
        }
    }

    /** validateConfiguration ha restituito false. */
    public static final class InvalidConfigurationException extends Exception {
        private final List<String> errors;

        InvalidConfigurationException(List<String> errors) {
            super("Configurazione non valida: " + errors);
            this.errors = errors;
        }

        public List<String> errors() { return errors; }
    }
}
```

`src/test/java/it/datastage/json/mock/Scenario.java`:

```java
package it.datastage.json.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.ibm.is.cc.javastage.api.ColumnMetadata;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Job di prova descritto in un file JSON: colonne, righe, proprietà, reject.
 */
public final class Scenario {

    public final String description;
    public final MockConfiguration configuration;
    public final MockInputLink input;
    public final MockOutputLink output;
    public final MockOutputLink reject; // null se lo scenario non ha reject link

    private Scenario(String description, MockConfiguration configuration, MockInputLink input,
                     MockOutputLink output, MockOutputLink reject) {
        this.description = description;
        this.configuration = configuration;
        this.input = input;
        this.output = output;
        this.reject = reject;
    }

    public static Scenario load(File file) throws IOException {
        // Decimali come scritti nel file: 120.50 resta 120.50.
        JsonNode root = new ObjectMapper()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false)
                .readTree(file);

        List<ColumnMetadata> inCols = columns(root.path("input").path("colonne"), "input");
        List<ColumnMetadata> outCols = columns(root.path("output").path("colonne"), "output");
        MockInputLink input = new MockInputLink(inCols, null);
        MockOutputLink output = new MockOutputLink(outCols, properties(root.path("output").path("proprieta")));

        int n = 0;
        for (JsonNode row : root.path("input").path("righe")) {
            n++;
            Map<String, Object> values = new LinkedHashMap<String, Object>();
            Iterator<Map.Entry<String, JsonNode>> it = row.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                ColumnMetadata col = input.getColumn(e.getKey());
                if (col == null) {
                    throw new IOException("Riga " + n + ": colonna '" + e.getKey() + "' non dichiarata in input.colonne");
                }
                values.put(e.getKey(), value(e.getValue(), col));
            }
            input.addRow(values);
        }

        MockConfiguration cfg = new MockConfiguration(properties(root.path("proprietaStage")))
                .addInput(input).addOutput(output);
        MockOutputLink reject = null;
        if (root.path("reject").asBoolean(true)) {
            reject = MockOutputLink.rejectFor(input);
            cfg.addReject(reject, input);
        }
        return new Scenario(root.path("descrizione").asText(file.getName()), cfg, input, output, reject);
    }

    /** Un oggetto o un array JSON diventa testo: è ciò che arriva in una colonna VarChar. */
    private static Object value(JsonNode v, ColumnMetadata col) {
        if (v == null || v.isNull()) return null;
        if (v.isContainerNode()) return v.toString();
        return SqlTypes.fromPlain(v.asText(), col);
    }

    private static List<ColumnMetadata> columns(JsonNode node, String where) throws IOException {
        if (!node.isArray() || node.size() == 0) throw new IOException("Manca " + where + ".colonne");
        List<ColumnMetadata> list = new ArrayList<ColumnMetadata>();
        for (JsonNode c : node) {
            list.add(SqlTypes.column(c.path("nome").asText(), c.path("tipo").asText("VarChar"),
                    c.path("nullable").asBoolean(true), c.path("lunghezza").asInt(0)));
        }
        return list;
    }

    private static Properties properties(JsonNode node) {
        Properties p = new Properties();
        Iterator<Map.Entry<String, JsonNode>> it = node.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            p.setProperty(e.getKey(), e.getValue().asText());
        }
        return p;
    }
}
```

`src/test/java/it/datastage/json/LocalRunner.java`:

```java
package it.datastage.json;

import com.ibm.is.cc.javastage.api.Processor;
import com.ibm.is.cc.javastage.logging.CC_JavaLogger;
import it.datastage.json.mock.Scenario;
import it.datastage.json.mock.StageRunner;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Esegue in locale il Processor su uno scenario e stampa input, output e reject.
 *
 * <pre>
 *   mvn test-compile exec:java
 *   mvn test-compile exec:java -Dexec.args="src/test/resources/scenari/due-json.json --debug"
 * </pre>
 * Da IDE: eseguire questa classe con lo scenario come argomento.
 * I log del Processor escono su stderr, le tabelle su stdout.
 */
public final class LocalRunner {

    private LocalRunner() { }

    public static void main(String[] args) throws Exception {
        String path = null;
        String className = JsonTransformer.class.getName();
        for (int i = 0; i < args.length; i++) {
            if ("--debug".equals(args[i])) CC_JavaLogger.setDebugEnabled(Boolean.TRUE);
            else if ("--class".equals(args[i]) && i + 1 < args.length) className = args[++i];
            else path = args[i];
        }
        if (path == null) {
            System.err.println("Uso: LocalRunner <scenario.json> [--debug] [--class nome.completo.Classe]");
            System.exit(2);
        }

        Scenario s = Scenario.load(new File(path));
        Processor processor = (Processor) Class.forName(className).newInstance();
        System.out.println("Scenario: " + s.description);
        System.out.println("Classe:   " + className);
        print("INPUT", s.input.rows());

        int exit = 0;
        try {
            StageRunner.run(processor, s.configuration);
        } catch (StageRunner.InvalidConfigurationException e) {
            System.out.println("\nCONFIGURAZIONE NON VALIDA (validateConfiguration = false)");
            for (String err : e.errors()) System.out.println("  - " + err);
            exit = 1;
        } catch (Exception e) {
            // Su DataStage un'eccezione da process() fa terminare il job con errore.
            System.out.println("\nJOB INTERROTTO: " + e);
            exit = 1;
        }

        print("OUTPUT", s.output.written());
        if (s.reject != null) print("REJECT", s.reject.written());
        for (String w : s.output.warnings()) System.out.println("AVVISO MOCK: " + w);
        System.exit(exit);
    }

    private static void print(String title, List<Map<String, Object>> rows) {
        System.out.println();
        System.out.println(title + " (" + rows.size() + " righe)");
        if (rows.isEmpty()) return;
        Set<String> header = new LinkedHashSet<String>(rows.get(0).keySet());
        List<String> cols = new ArrayList<String>(header);
        int[] width = new int[cols.size()];
        for (int i = 0; i < cols.size(); i++) {
            width[i] = cols.get(i).length();
            for (Map<String, Object> r : rows) width[i] = Math.max(width[i], cell(r.get(cols.get(i))).length());
        }
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) line.append(pad(cols.get(i), width[i])).append(" | ");
        System.out.println(line);
        for (Map<String, Object> r : rows) {
            line.setLength(0);
            for (int i = 0; i < cols.size(); i++) line.append(pad(cell(r.get(cols.get(i))), width[i])).append(" | ");
            System.out.println(line);
        }
    }

    private static String cell(Object v) {
        if (v == null) return "(null)";
        String s = String.valueOf(v);
        return s.length() > 60 ? s.substring(0, 57) + "..." : s;
    }

    private static String pad(String s, int w) {
        StringBuilder b = new StringBuilder(s);
        while (b.length() < w) b.append(' ');
        return b.toString();
    }
}
```

`src/test/java/com/ibm/is/cc/javastage/logging/CC_JavaLogger.java`:

```java
package com.ibm.is.cc.javastage.logging;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

/**
 * SOLO PER L'ESECUZIONE LOCALE.
 *
 * <p>{@code com.ibm.is.cc.javastage.api.Logger} delega ogni chiamata a questa classe, che non è in
 * {@code ccjava-api.jar}: sull'engine arriva dai JAR di DataStage e scrive nel log del job.
 * Qui la sostituiamo con una versione che stampa sulla console e conserva i messaggi per i test.
 * Sta in src/test, quindi non finisce nel JAR da distribuire.</p>
 *
 * <p>Il debug è attivo come sull'engine con la variabile d'ambiente JAVASTAGE_API_DEBUG=1,
 * oppure in locale con -Djavastage.debug=true.</p>
 */
public final class CC_JavaLogger {

    /** Messaggio registrato, per i test. */
    public static final class Entry {
        public final String level;
        public final String messageId;
        public final String text;

        Entry(String level, String messageId, String text) {
            this.level = level;
            this.messageId = messageId;
            this.text = text;
        }

        @Override public String toString() { return level + " " + messageId + " " + text; }
    }

    private static final List<Entry> ENTRIES = Collections.synchronizedList(new ArrayList<Entry>());
    private static String componentId = "JAVA";
    private static Boolean debugOverride;

    private CC_JavaLogger() { }

    public static void fatal(String msg) { log("FATAL", 15, msg); }
    public static void warn(String msg) { log("WARN", 13, msg); }
    public static void info(String msg) { log("INFO", 12, msg); }
    public static void debug(String msg) { if (isDebugEnabled()) log("DEBUG", 11, msg); }
    public static void warn(int number, String msg) { log("WARN", number, msg); }
    public static void info(int number, String msg) { log("INFO", number, msg); }
    public static void debug(int number, String msg) { if (isDebugEnabled()) log("DEBUG", number, msg); }

    public static String getComponentID() { return componentId; }

    public static void setComponentID(String id) {
        if (id == null || id.isEmpty() || id.length() > 8) {
            throw new IllegalArgumentException("componentID: da 1 a 8 caratteri");
        }
        componentId = id;
    }

    public static boolean isDebugEnabled() {
        if (debugOverride != null) return debugOverride;
        return "1".equals(System.getenv("JAVASTAGE_API_DEBUG")) || Boolean.getBoolean("javastage.debug");
    }

    // ---- solo locale ----

    public static void setDebugEnabled(Boolean enabled) { debugOverride = enabled; }
    public static List<Entry> entries() { return new ArrayList<Entry>(ENTRIES); }
    public static void reset() { ENTRIES.clear(); componentId = "JAVA"; debugOverride = null; }

    private static void log(String level, int number, String msg) {
        // Formato dell'ID simile a quello di DataStage: IIS-CONN-<componente>-<numero a 5 cifre>.
        String id = String.format("IIS-CONN-%s-%05d", componentId, number);
        ENTRIES.add(new Entry(level, id, msg));
        String time = new SimpleDateFormat("HH:mm:ss.SSS").format(new Date());
        System.err.printf("%s %-5s %s %s%n", time, level, id, msg);
    }
}
```

### Test JUnit

`src/test/java/it/datastage/json/JsonTransformerTest.java`:

```java
package it.datastage.json;

import com.ibm.is.cc.javastage.logging.CC_JavaLogger;
import it.datastage.json.mock.MockConfiguration;
import it.datastage.json.mock.MockInputLink;
import it.datastage.json.mock.MockOutputLink;
import it.datastage.json.mock.Scenario;
import it.datastage.json.mock.StageRunner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static it.datastage.json.mock.SqlTypes.column;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonTransformerTest {

    private static final String UTENTE = "{\"utente\":{\"nome\":\"Mario\",\"cognome\":\"Rossi\"},"
            + "\"matricola\":\"ID01\",\"data_aggiornamento\":\"2026-11-30\"}";

    private MockInputLink input;
    private MockOutputLink output;
    private MockOutputLink reject;

    @BeforeEach
    void setUp() {
        CC_JavaLogger.reset();
        CC_JavaLogger.setDebugEnabled(Boolean.FALSE);
    }

    @AfterEach
    void tearDown() {
        CC_JavaLogger.reset();
    }

    /** Job con colonne id (Integer) e payload (LongVarChar), e un reject link se richiesto. */
    private MockConfiguration job(boolean withReject, String jsonMapping, Object[]... rows) {
        input = new MockInputLink(Arrays.asList(column("id", "Integer", false, 0), column("payload", "LongVarChar")), null);
        for (Object[] r : rows) input.addRow(r);
        Properties stage = new Properties();
        stage.setProperty("JsonColumns", "payload");
        Properties link = new Properties();
        if (jsonMapping != null) link.setProperty("JsonMapping", jsonMapping);
        output = new MockOutputLink(Arrays.asList(
                column("id", "Integer", false, 0), column("nome", "VarChar"), column("cognome", "VarChar"),
                column("matricola", "VarChar"), column("data_Aggiornamento", "Date"), column("utente", "VarChar")), link);
        MockConfiguration cfg = new MockConfiguration(stage).addInput(input).addOutput(output);
        if (withReject) {
            reject = MockOutputLink.rejectFor(input);
            cfg.addReject(reject, input);
        }
        return cfg;
    }

    @Test
    void estraeLeChiaviIndicateDalleColonneDiOutput() throws Exception {
        StageRunner.run(new JsonTransformer(), job(true, null, new Object[] { 1L, UTENTE }));

        Map<String, Object> row = output.written().get(0);
        assertEquals(1L, row.get("id"));
        assertEquals("Mario", row.get("nome"));
        assertEquals("Rossi", row.get("cognome"));
        assertEquals("ID01", row.get("matricola"));
        assertEquals(java.sql.Date.valueOf("2026-11-30"), row.get("data_Aggiornamento"));
        assertEquals("{\"nome\":\"Mario\",\"cognome\":\"Rossi\"}", row.get("utente"));
    }

    @Test
    void jsonMalformatoVaNelReject() throws Exception {
        String rotto = UTENTE.replace("\"Mario\"", "\"Mario");
        StageRunner.run(new JsonTransformer(), job(true, null, new Object[] { 1L, rotto }, new Object[] { 2L, UTENTE }));

        assertEquals(1, output.written().size());
        assertEquals(1, reject.written().size());
        Map<String, Object> r = reject.written().get(0);
        assertEquals(1L, r.get("id"));
        assertEquals(1, r.get("ERRORCODE"));
        assertTrue(((String) r.get("ERRORTEXT")).startsWith("JSON non valido: Unexpected character"));
        // Il contenuto del JSON non deve comparire nel motivo.
        assertTrue(!((String) r.get("ERRORTEXT")).contains("Rossi"));
    }

    @Test
    void senzaRejectLinkIlJobSiInterrompe() {
        assertThrows(Exception.class, () -> StageRunner.run(new JsonTransformer(), job(false, null, new Object[] { 1L, "{" })));
    }

    @Test
    void chiaveAssenteDiventaNull() throws Exception {
        StageRunner.run(new JsonTransformer(), job(true, null, new Object[] { 1L, "{\"altro\":1}" }, new Object[] { 2L, null }));

        assertEquals(2, output.written().size());
        assertNull(output.written().get(0).get("nome"));
        assertNull(output.written().get(1).get("utente"));
    }

    @Test
    void percorsoEsplicitoVinceSullaRicerca() throws Exception {
        String json = "{\"cliente\":{\"nome\":\"Anna\"},\"agente\":{\"nome\":\"Luca\"}}";
        StageRunner.run(new JsonTransformer(), job(true, "nome=payload:/agente/nome", new Object[] { 1L, json }));
        assertEquals("Luca", output.written().get(0).get("nome"));
    }

    @Test
    void chiaveAmbiguaVaNelReject() throws Exception {
        String json = "{\"cliente\":{\"nome\":\"Anna\"},\"agente\":{\"nome\":\"Luca\"}}";
        StageRunner.run(new JsonTransformer(), job(true, null, new Object[] { 1L, json }));
        assertEquals(0, output.written().size());
        assertTrue(((String) reject.written().get(0).get("ERRORTEXT")).contains("ambigua"));
    }

    @Test
    void tipiConvertitiSecondoLaColonna() throws Exception {
        input = new MockInputLink(Arrays.asList(column("payload", "LongVarChar")), null);
        input.addRow("{\"i\":12,\"b\":99999999999,\"d\":10.50,\"t\":true,\"ts\":\"2026-11-30T10:20:30\",\"arr\":[1,{\"x\":2}]}");
        Properties stage = new Properties();
        stage.setProperty("JsonColumns", "payload");
        output = new MockOutputLink(Arrays.asList(column("i", "Integer"), column("b", "BigInt"), column("d", "Decimal"),
                column("t", "Bit"), column("ts", "Timestamp"), column("arr", "VarChar")), null);
        StageRunner.run(new JsonTransformer(), new MockConfiguration(stage).addInput(input).addOutput(output));

        Map<String, Object> row = output.written().get(0);
        assertEquals(12L, row.get("i"));
        assertEquals(new BigInteger("99999999999"), row.get("b"));
        assertEquals(new BigDecimal("10.50"), row.get("d"));
        assertEquals(1, row.get("t"));
        assertEquals(java.sql.Timestamp.valueOf("2026-11-30 10:20:30"), row.get("ts"));
        assertEquals("[1,{\"x\":2}]", row.get("arr"));
    }

    @Test
    void nomiDiColonnaSenzaDistinzioneDiMaiuscole() throws Exception {
        MockConfiguration cfg = job(true, "NOME=PAYLOAD:/utente/cognome", new Object[] { 7L, UTENTE });
        cfg.getUserProperties().setProperty("JsonColumns", "Payload");
        StageRunner.run(new JsonTransformer(), cfg);
        assertEquals(7L, output.written().get(0).get("id"));
        assertEquals("Rossi", output.written().get(0).get("nome"));
    }

    @Test
    void ilMockSegnalaComeLApiTipiENullErrati() {
        MockOutputLink out = new MockOutputLink(Arrays.asList(column("n", "Integer", false, 0)), null);
        assertThrows(IllegalArgumentException.class, () -> out.getOutputRecord().setValue("n", null));
        com.ibm.is.cc.javastage.api.OutputRecord r = out.getOutputRecord();
        r.setValue("N", 1);                        // Integer al posto di Long
        assertThrows(ClassCastException.class, () -> out.writeRecord(r));
    }

    @Test
    void configurazioneErrataRestituisceGliErrori() {
        MockConfiguration cfg = job(true, "zz=payload:utente");
        cfg.getUserProperties().setProperty("JsonColumns", "paylod");
        StageRunner.InvalidConfigurationException e = assertThrows(StageRunner.InvalidConfigurationException.class,
                () -> StageRunner.run(new JsonTransformer(), cfg));
        assertEquals(4, e.errors().size());
    }

    @Test
    void ilLogRiportaAvvioRejectERiepilogo() throws Exception {
        String rotto = "{";
        StageRunner.run(new JsonTransformer(), job(true, null, new Object[] { 1L, UTENTE }, new Object[] { 2L, rotto }));

        List<CC_JavaLogger.Entry> log = CC_JavaLogger.entries();
        assertEquals("INFO", log.get(0).level);
        assertTrue(log.get(0).text.startsWith("Avvio nodo 1/1"));
        assertTrue(log.get(1).text.startsWith("Riga 2 scartata"));
        assertEquals("WARN", log.get(2).level);
        assertTrue(log.get(2).text.contains("lette 2, scritte 1, scartate 1"));
        assertEquals(3, log.size()); // debug spento: nessun messaggio per riga
    }

    @Test
    void ilDebugTracciaLaProvenienzaSenzaIValori() throws Exception {
        CC_JavaLogger.setDebugEnabled(Boolean.TRUE);
        StageRunner.run(new JsonTransformer(), job(true, null, new Object[] { 1L, UTENTE }));

        String debug = null;
        for (CC_JavaLogger.Entry e : CC_JavaLogger.entries()) if ("DEBUG".equals(e.level)) debug = e.text;
        assertTrue(debug.contains("id<input"));
        assertTrue(debug.contains("nome<ricerca"));
        assertTrue(!debug.contains("Mario"));
    }

    @Test
    void lAvvisoPerRigaSiFermaAllaSoglia() throws Exception {
        Object[][] rows = new Object[25][];
        for (int i = 0; i < rows.length; i++) rows[i] = new Object[] { (long) i, "{" };
        StageRunner.run(new JsonTransformer(), job(true, null, rows));

        int perRow = 0;
        for (CC_JavaLogger.Entry e : CC_JavaLogger.entries()) if (e.text.contains("scartata")) perRow++;
        assertEquals(JsonTransformer.MAX_REJECT_WARNINGS, perRow);
        assertEquals(25, reject.written().size());
    }

    @Test
    void gliScenariDiEsempioSiCaricano() throws Exception {
        for (String name : new String[] { "esempio-utente.json", "due-json.json" }) {
            Scenario s = Scenario.load(new File("src/test/resources/scenari/" + name));
            StageRunner.run(new JsonTransformer(), s.configuration);
            assertTrue(s.output.written().size() > 0, name);
        }
    }
}
```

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
