# Manuale sintetico: partire da zero con Java Integration

Questo manuale è riutilizzabile come traccia per un nuovo progetto. Descrive
come organizzare il codice, svilupparlo con Maven, provarlo localmente e
distribuire su IBM DataStage 11.7. Per i dettagli dell'API fare riferimento
anche alla [guida di integrazione del repository](JavaIntegrationGuide.it.md)
e ai link IBM in fondo.

## Riassunto rapido

- DataStage carica una classe utente che estende
  `com.ibm.is.cc.javastage.api.Processor`; non lancia un'applicazione Java con
  `main()`.
- La stage chiama `validateConfiguration(...)` per controllare link e
  configurazione e `process()` per elaborare i record.
- I metodi per lo scambio dei record sono **`InputLink.readRecord()`** e
  **`OutputLink.writeRecord(...)`**. Non si tratta di `readCount`: il primo
  legge una riga, il secondo invia una riga.
- Il codice specifico DataStage va tenuto separato dalla logica di parsing e
  trasformazione. La logica separata si può testare con JUnit e input mockati,
  senza avviare DataStage.
- Maven è utilizzabile per compilazione, test e packaging. `ccjava-api.jar` non
  è normalmente reperibile da Maven Central: va installato in un repository
  Maven aziendale o, per sviluppo locale, nel repository Maven locale.
- I test locali non sostituiscono la verifica finale sull'engine: solo
  DataStage verifica realmente classpath distribuito, configurazione dei link,
  conversioni di tipo e comportamento parallelo.

## Architettura consigliata

Per trasformare una colonna JSON già presente in un job, iniziare con una
Java Integration stage configurata come **transformer**, non con una connector
stage proprietaria:

```text
input DataStage -- payload: VarChar --> Java Integration -- campi --> output
```

Separare le responsabilità in due parti:

1. **Core indipendente da DataStage**: riceve una `String` JSON, la analizza,
   valida i campi e restituisce un oggetto risultato. Non importa classi IBM.
2. **Adapter DataStage**: estende `Processor`, legge/scrive tramite API IBM e
   converte i record DataStage nel modello accettato dal core.

In questo modo la maggior parte della logica è testabile con normali test Java.
La connector stage custom serve quando si deve costruire un componente di
connettività riutilizzabile con proprie proprietà, metadati o modalità di
accesso a una sorgente/destinazione; non è il requisito per estrarre valori da
un campo JSON già letto dal job.

### Layout Maven possibile

Per un progetto semplice usare un solo modulo, con package separati. Se si
prevede di riutilizzare la logica o distribuirla separatamente, usare un
progetto multi-modulo:

```text
json-datastage/
  pom.xml                         # parent/aggregator
  json-core/
    pom.xml
    src/main/java/...             # parsing e trasformazione, nessuna API IBM
    src/test/java/...             # test unitari del core
  datastage-adapter/
    pom.xml
    src/main/java/...             # Processor, InputLink, OutputLink
    src/test/java/...             # test del mapping/adapter
```

Il modulo `datastage-adapter` dipende da `json-core` e dall'API IBM; il core
resta compilabile e testabile senza Information Server. Per un primo progetto
piccolo, mantenere un unico repository Maven è in genere più semplice che
continuare a modificare il sample legacy Ant/Eclipse.

## Maven e dipendenza IBM

Maven non è in conflitto con Java Integration: DataStage alla fine ha bisogno
della classe compilata e del JAR applicativo nel classpath della stage, non del
file `pom.xml`. Maven gestisce compilazione, test e creazione degli artefatti.

Il JAR `ccjava-api.jar` si trova nell'installazione Information Server, ad
esempio in `<ISDIR>/Server/DSComponents/bin`, oppure nel pacchetto sample
IBM. Non aggiungere il JAR IBM dentro il JAR applicativo. Registrarlo nel
repository Maven locale o in un repository privato, ad esempio:

```powershell
mvn install:install-file `
  -Dfile="C:\percorso\InformationServer\Server\DSComponents\bin\ccjava-api.jar" `
  -DgroupId=com.ibm.is.cc.javastage `
  -DartifactId=ccjava-api `
  -Dversion=11.7.0-local `
  -Dpackaging=jar
```

Nel `pom.xml` dell'adapter dichiararlo come dipendenza fornita dall'ambiente
DataStage (`provided`):

```xml
<dependency>
  <groupId>com.ibm.is.cc.javastage</groupId>
  <artifactId>ccjava-api</artifactId>
  <version>11.7.0-local</version>
  <scope>provided</scope>
</dependency>
```

Questi coordinate sono un esempio locale, non coordinate IBM ufficiali. In un
team è preferibile pubblicare l'API approvata dall'installazione di riferimento
in un repository Maven privato con versionamento interno documentato. Non
mescolare versioni di `ccjava-api.jar` provenienti da installazioni/fix pack
diversi.

Impostare la versione Java di compilazione in base alla versione effettivamente
supportata dal proprio Information Server engine e dalla sua JVM. Il sample
presente qui usa `source/target 1.6` e la guida IBM 11.7 citata indica Java 6
SDK per il setup: non alzare la versione del bytecode senza aver verificato
compatibilità su tutti i nodi runtime.

Il parser JSON (Jackson, Gson o equivalente) è una dipendenza utente, distinta
dall'API IBM. In produzione distribuire il suo JAR e tutti i JAR transitivi
sull'engine e metterli nel `Classpath` della stage; in alternativa usare un
JAR applicativo assemblato che includa le dipendenze utente, escludendo sempre
le classi IBM/DataStage. Allineare il formato del classpath al sistema e alla
configurazione DataStage installata.

## Contratto dei record e schemi

Definire il contratto prima di implementare la classe:

| Elemento | Decisione da prendere |
|---|---|
| Input | Nome colonna, per esempio `payload`; tipo stringa DataStage (`VarChar`/`NVarChar`) e dimensione |
| JSON | Oggetto singolo o array; percorsi dei campi, inclusi eventuali campi annidati |
| Output | Nome, tipo DataStage, precisione/scala e nullabilità di ogni campo estratto |
| Errori | Gestire input malformato o campi obbligatori assenti su reject link oppure interrompere il job |
| Parallelismo | Ogni riga deve poter essere trasformata senza dipendere da stato condiviso tra processi |

Per iniziare usare uno schema di output esplicito. RCP può propagare colonne
DataStage non dichiarate a priori, ma non crea automaticamente una colonna per
ogni chiave arbitraria contenuta nel JSON. Campi dinamici richiedono un
progetto specifico di metadati/RCP.

## Scheletro dell'adapter

Il seguente frammento mostra il confine con DataStage; `JsonMapper` rappresenta
la logica del core, da implementare e testare separatamente. I nomi di colonna
devono corrispondere esattamente ai link configurati nel job.

```java
public class JsonTransformer extends Processor {
    private InputLink input;
    private OutputLink output;
    private JsonMapper mapper;

    public Capabilities getCapabilities() {
        Capabilities c = new Capabilities();
        c.setMinimumInputLinkCount(1);
        c.setMaximumInputLinkCount(1);
        c.setMinimumOutputStreamLinkCount(1);
        c.setMaximumOutputStreamLinkCount(1);
        c.setMaximumRejectLinkCount(0);
        return c;
    }

    public boolean validateConfiguration(
            Configuration configuration, boolean isRuntime) throws Exception {
        if (configuration.getInputLinkCount() != 1
                || configuration.getStreamOutputLinkCount() != 1) {
            return false;
        }
        input = configuration.getInputLink(0);
        output = configuration.getOutputLink(0);
        return true;
    }

    public void process() throws Exception {
        InputRecord row;
        while ((row = input.readRecord()) != null) {
            String json = (String) row.getValue("payload");
            JsonResult result = mapper.parse(json);

            OutputRecord out = output.getOutputRecord();
            out.setValue("customerId", result.getCustomerId());
            out.setValue("email", result.getEmail());
            output.writeRecord(out);
        }
    }
}
```

Il frammento è uno schema, non un file pronto a compilare: `JsonMapper` e
`JsonResult` sono classi del progetto e devono essere inizializzate, per
esempio nel costruttore o in `initialize()`. Aggiungere una strategia esplicita
per righe null, conversioni, JSON malformato e reject. Non assumere che la
configurazione dei nomi e tipi dei link sia corretta solo perché il codice
compila.

DataStage crea la JVM e istanzia il `Processor`; la stage usa
`validateConfiguration()` per fornire i link, quindi richiama
`process()`. Nel pattern documentato l'adapter continua a leggere finché
`readRecord()` restituisce `null`. `writeRecord(...)` invia un record, non
scrive necessariamente un file locale: è il link di output collegato nel job a
decidere la destinazione.

## Come testare in locale senza DataStage

Non è necessario mockare l'intera JVM DataStage per verificare il parsing.
Testare a livelli:

1. **Test unitari del core (senza API IBM).** Passare stringhe JSON note al
   mapper e verificare valori, conversioni, campi mancanti/null, caratteri
   escaped, strutture annidate e JSON non valido. Questi test girano con
   `mvn test` anche su una macchina senza Information Server.
2. **Test di flusso dell'adapter.** Incapsulare lettura e scrittura in piccole
   interfacce applicative, per esempio `RecordSource` e `RecordSink`, oppure
   fare un test con mock di `InputLink` e `OutputLink`. Fornire sequenze di
   record in memoria, verificare record emessi e conteggio, e controllare il
   comportamento d'errore. Questo simula l'I/O dei record, non il motore
   parallelo DataStage.
3. **Harness locale opzionale.** Una classe `main()` separata può leggere
   file JSON Lines o fixture e stampare/scrivere risultati. Tenerla fuori dal
   `Processor` e non configurarla come classe utente dello stage.
4. **Smoke test su DataStage.** Quando i test locali sono verdi, distribuire
   JAR e dipendenze su engine tier, configurare il job di prova con gli stessi
   nomi e tipi colonna e verificare log, output, reject e comportamento sui
   nodi effettivi.

Mockare `readRecord()`/`writeRecord()` è quindi possibile come approccio, ma
non basta a dichiarare il job pronto: i mock non verificano il bootstrap della
stage, la mappatura dei tipi, l'RCP, il classpath sui player né la semantica del
reject link. Per mantenere il test facile, è meglio che le regole JSON vivano
nel core e che l'adapter DataStage resti sottile.

## Separare il nuovo progetto dal sample

**Raccomandazione:** creare un nuovo progetto Maven, senza sovrascrivere il
sample. Il repository attuale è un sample legacy con `build.xml`, sorgenti in
`src/`, `ccjava-api.jar` locale e job esportati in `Sample.dsx`; non contiene
un `pom.xml`. Mantenerlo intatto conserva gli esempi di configurazione e i job
DSX come riferimento.

Se si desidera un solo repository, aggiungere un nuovo modulo/cartella Maven
accanto al sample e lasciare separati i build file. Per un progetto riusabile
più pulito, creare un repository autonomo; condividere il codice comune solo
quando c'è una ragione concreta e mantenere il modulo core privo di dipendenze
IBM. Non portare nel nuovo progetto i sorgenti `JavaPackTransformer` come
modello: usa la vecchia API `com.ascentialsoftware.jds`, non il modello
`Processor` di Java Integration.

## Riferimenti IBM

- [Writing Java code to use in jobs](https://www.ibm.com/docs/en/iis/11.7.0?topic=code-writing-java-use-in-jobs)
- [Integrating Java code](https://www.ibm.com/docs/en/iis/11.7.0?topic=connections-java-code)
- [Setting up the development environment](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-setting-up-your-development-environment)
- [Implementing Processor methods](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-implementing-abstract-methods-processor-class)
- [Reading records from an input link](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-reading-records-from-input-link)
- [Writing records to an output link](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-writing-records-output-link)
- [Data types](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-data-types)
- [Runtime column propagation](https://www.ibm.com/docs/en/iis/11.7.0?topic=jobs-runtime-column-propagation)
