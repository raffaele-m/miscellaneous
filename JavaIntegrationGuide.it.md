# Guida all'integrazione Java con DataStage 11.7

Questa guida riassume il funzionamento della **Java Integration stage** e lo
collega agli esempi presenti in questo repository. È pensata come punto di
partenza per un'applicazione Java che riceve una colonna contenente JSON e
produce colonne DataStage.

Per una traccia riutilizzabile per avviare un progetto indipendente, con Maven
e test locali, vedere anche il [manuale sintetico di avvio](ManualeAvvioJavaIntegration.it.md).

## In breve: cosa viene integrato

La Java Integration stage è una stage parallela DataStage che carica una classe
Java scelta nella configurazione del job e la invoca durante l'esecuzione. Il
codice non viene eseguito come un programma autonomo né come una UDF
tradizionale: è DataStage che crea la JVM, istanzia la classe e le passa
configurazione, link e record tramite l'API Java Integration (`ccjava-api.jar`).

La stessa stage può essere configurata come sorgente, target, transformer o
lookup. Per nuovi job paralleli IBM raccomanda Java Integration rispetto alle
vecchie stage Java; per i job server occorre invece una delle stage Java più
datate.

Per il caso descritto qui — leggere una riga con un campo JSON ed estrarne i
valori — il punto di partenza più semplice è un **transformer**:

```text
stage a monte -> Java Integration -> stage a valle
                    input JSON        colonne estratte
```

Non serve creare subito una connector stage con una UI e metadati proprietari:
Java Integration consente già di implementare la trasformazione dei record in
una classe `Processor`. Una connector stage custom è un progetto più ampio,
necessario se si vuole offrire una nuova sorgente/destinazione riutilizzabile
con configurazione e metadati propri; non è richiesta per trasformare una
colonna JSON già presente nel job.

## Struttura del codice e ciclo di vita

La classe configurata nello stage deve estendere
`com.ibm.is.cc.javastage.api.Processor`. I due metodi astratti da implementare
sono:

- `validateConfiguration(Configuration, boolean)`: riceve la configurazione
  corrente durante design-time e runtime. Qui il codice verifica numero e tipo
  di link, acquisisce gli `InputLink`/`OutputLink` e, se necessario, le
  proprietà impostate nell'editor. Restituisce `false` se la configurazione non
  è valida.
- `process()`: legge i record di input, li trasforma e li scrive sui link di
  output. Deve continuare a consumare i record fino a quando
  `InputLink.readRecord()` restituisce `null`.

`getCapabilities()` dichiara quanti link di input, output e reject la classe
supporta e se la stage è una sorgente/wave generator. Le capacità dichiarate
devono corrispondere alla topologia prevista nel job. `initialize()` e
`terminate()` sono disponibili per preparare e rilasciare risorse; la classe
può inoltre esporre proprietà custom, logging, metadati e supporto al reject.

Per ogni riga il flusso tipico è:

1. `InputLink.readRecord()` restituisce un `InputRecord` o `null` a fine input.
2. `InputRecord.getValue("nome_colonna")` o `getValue(indice)` legge il valore.
3. La logica Java converte/valida i dati.
4. `OutputLink.getOutputRecord()` crea un record di output; `setValue(...)`
   valorizza i campi e `writeRecord(...)` lo invia al link.
5. Se previsto, una riga non valida può essere scritta sul reject link tramite
   `getRejectRecord(...)`, completando i campi d'errore.

La stage viene eseguita nel motore parallelo. DataStage crea JVM per i processi
player associati alla stage; il codice può quindi essere eseguito in più
istanze/nodi. Evitare di basare la correttezza su stato statico o condiviso tra
righe/processi, e verificare che dipendenze e file siano accessibili da tutti i
nodi che eseguono il job.

## Due modi per mappare i record

### Mapping per colonne (consigliato per iniziare con JSON)

La classe usa direttamente `InputRecord` e `OutputRecord`. I nomi e i tipi
delle colonne sono definiti nei link DataStage e si leggono anche tramite
`Link.getColumnMetadata()`.

Vantaggi per il caso JSON:

- la colonna di input contenente il documento è una `String`;
- i campi estratti sono assegnati esplicitamente alle colonne di output;
- la trasformazione e la gestione degli errori restano visibili nel codice;
- non occorre modellare ogni schema JSON come un JavaBean.

Il job deve definire le colonne di output e i loro tipi DataStage. Il codice
deve assegnare i valori compatibili con quei tipi. DataStage e Java hanno tipi
diversi: la Java Integration stage effettua conversioni tra tipi DataStage e
tipi Java, ma la scelta e la compatibilità dei tipi vanno comunque verificate
nel job.

### Mapping tramite JavaBeans

In alternativa, il record può essere rappresentato da un JavaBean. Il bean deve
avere un costruttore pubblico senza argomenti, getter e setter per ciascuna
proprietà e tipi supportati dalla stage. Tra questi: `String`, primitive e
wrapper numerici, `BigInteger`, `BigDecimal`, `byte[]`, `Date`, `Time` e
`Timestamp`.

La classe `Processor` implementa `getBeanForInput(Link)` e
`getBeanForOutput(Link)` restituendo le classi bean. Nell'editor di DataStage si
configura poi il mapping tra nome della proprietà JavaBean e nome della colonna
DataStage. Questa modalità è pratica se lo schema è stabile e si desidera un
modello Java tipizzato; è meno flessibile quando le chiavi del JSON sono
variabili o annidate.

## Come applicarlo alla stringa JSON

Per una prima versione, conviene concordare uno schema preciso:

| Direzione | Esempio |
|---|---|
| Input DataStage | `payload` di tipo `VarChar` (o `NVarChar`) con un oggetto JSON |
| Output DataStage | una colonna per ciascun campo da estrarre, con tipo/nullable definiti |
| Riga non valida | reject link con motivo/errore, oppure errore di job secondo il contratto scelto |

Il `Processor` legge `payload` come stringa, la analizza con una libreria JSON
(ad esempio Jackson o Gson), controlla presenza, nullabilità e tipo dei campi
attesi, quindi imposta le colonne di output per nome e scrive il record. La
libreria scelta e tutti i suoi JAR devono essere distribuiti e inclusi nel
classpath runtime sui nodi engine: `ccjava-api.jar` fornisce l'API DataStage,
non un parser JSON.

È preferibile evitare parsing JSON manuale con split o espressioni regolari:
escape, valori annidati, array, Unicode e `null` rendono fragile quel metodo.
Per prima cosa decidere esplicitamente:

- se ogni riga contiene un solo oggetto JSON o anche array/documenti multipli;
- i percorsi dei campi da estrarre, inclusi quelli annidati;
- conversioni e gestione di campi assenti o `null`;
- se un JSON malformato va sul reject link o deve interrompere il job;
- la strategia per campi aggiuntivi/non previsti.

Runtime column propagation (RCP) può propagare colonne di link ulteriori
rispetto a quelle esplicitamente definite, ma non trasforma automaticamente
chiavi arbitrarie del JSON in colonne DataStage. Per un primo connettore
applicativo è quindi più prevedibile fissare lo schema di output; se invece
serve uno schema dinamico occorre progettare e testare esplicitamente la
gestione dei metadati e dell'RCP.

## Dal sorgente al job eseguibile

1. **Preparare l'ambiente.** Usare il JDK/API compatibili con la versione e il
   fix pack di Information Server installati. La documentazione 11.7 citata
   indica Java 6 SDK per il setup; il `build.xml` di questo repository compila
   con `source="1.6"` e `target="1.6"`. Verificare la versione Java effettivamente
   supportata dal proprio engine invece di assumere che un JDK moderno sia
   intercambiabile.
2. **Compilare contro l'API.** Aggiungere `ccjava-api.jar` al classpath di
   compilazione; IBM lo distribuisce in
   `<ISDIR>/Server/DSComponents/bin` sull'engine oppure nell'archivio sample
   sui client. In questo repository l'API è `lib/ccjava-api.jar`.
3. **Creare il JAR applicativo.** Il JAR deve contenere le classi utente e le
   eventuali classi proprie. Non includere una copia delle classi API DataStage
   nel JAR utente: l'ambiente runtime DataStage fornisce i propri JAR API.
4. **Distribuire i file sull'engine tier.** Copiare il JAR applicativo e i JAR
   di terze parti in un percorso leggibile dai processi engine/player, idealmente
   coerente su tutti i nodi.
5. **Configurare Java Integration nel job.** Nel campo `Classpath` indicare
   il JAR dell'applicazione e le dipendenze utente; selezionare la classe
   completa, per esempio `com.acme.datastage.JsonTransformer`. Configurare
   numero e metadati dei link e, per la modalità JavaBean, la mappatura
   proprietà/colonna.
6. **Validare ed eseguire.** Prima compilare il job e verificare che la classe
   sia visibile dal classpath; poi provare input validi, campi mancanti/null,
   valori con tipi errati e JSON malformato, verificando output e reject sul
   motore DataStage.

Il `docs/SampleGettingStarted.html` incluso nel progetto mostra il percorso
completo del sample: `ant clean build` genera `jars/Samples.jar`, il JAR viene
copiato sull'engine tier e il suo percorso è passato alla proprietà `Classpath`
(nel sample tramite il parametro `usercp`). Il pulsante di selezione classe
nell'editor permette di verificare che la classe sia trovata dal classpath.

## Come leggere gli esempi di questo repository

- `Transformer.java`: esempio più vicino al mapping per colonne; eredita da
  `Processor`, salva i link in `validateConfiguration()`, legge con
  `InputRecord` e scrive con `OutputRecord`.
- `JavaBeansTransformer.java`, `InputBean.java`, `OutputBean.java`: esempio di
  mapping tramite bean e reject link. Il job sample contiene anche le
  mappature proprietà/colonna.
- `IntValueGenerator.java`: esempio di proprietà custom e stage sorgente.
- `JavaPackTransformer.java`: esempio di compatibilità con il vecchio Java Pack
  API (`com.ascentialsoftware.jds.Stage`), non è il modello da cui partire per
  una nuova implementazione basata su `Processor`.
- `build.xml`: compila contro `lib/ccjava-api.jar` e crea `jars/Samples.jar`.
- `Sample.dsx`: esempi di configurazione stage, classpath, classi utente e
  mapping dei bean.

## Riferimenti

- [IBM: Writing Java code to use in jobs (Java Integration stage)](https://www.ibm.com/docs/en/iis/11.7.0?topic=code-writing-java-use-in-jobs)
- [IBM: Integrating Java code](https://www.ibm.com/docs/en/iis/11.7.0?topic=connections-java-code)
- [IBM: Setting up the development environment](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-setting-up-your-development-environment)
- [IBM: Implementing Processor methods](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-implementing-abstract-methods-processor-class)
- [IBM: Compiling Java code](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-compiling-java-code)
- [IBM: Reading records from an input link](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-reading-records-from-input-link)
- [IBM: Writing records to an output link](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-writing-records-output-link)
- [IBM: Using JavaBeans](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-using-javabeans)
- [IBM: Data types](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-data-types)
