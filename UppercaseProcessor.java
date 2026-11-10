package it.com.sandbox;

// Queste classi arrivano da ccjava-api.jar.
import com.ibm.is.cc.javastage.api.Capabilities;
import com.ibm.is.cc.javastage.api.Configuration;
import com.ibm.is.cc.javastage.api.InputRecord;
import com.ibm.is.cc.javastage.api.InputLink;
import com.ibm.is.cc.javastage.api.OutputRecord;
import com.ibm.is.cc.javastage.api.OutputLink;
import com.ibm.is.cc.javastage.api.Processor;

import java.util.HashSet;
import java.util.Set;

// Questa è la classe che DataStage caricherà dalla configurazione dello stage.
public class UppercaseProcessor extends Processor {

    // Riferimento al link dal quale arrivano i record.
    private InputLink inputLink;

    // Riferimento al link sul quale invieremo i record trasformati.
    private OutputLink outputLink;

    // Riutilizziamo la trasformazione già provata nel programma locale.
    private final UppercaseTransformer upCaseTransformer = new UppercaseTransformer();

    // DataStage usa questo metodo per sapere quali link può collegare allo stage.
    @Override
    public Capabilities getCapabilities() {
        // Creiamo l'oggetto che descrive le capacità di questo Processor.
        Capabilities capabilities = new Capabilities();

        // Dichiariamo che è richiesto esattamente un link di input.
        capabilities.setMinimumInputLinkCount(1);
        capabilities.setMaximumInputLinkCount(1);

        // Dichiariamo che è richiesto esattamente un link di output normale.
        capabilities.setMinimumOutputStreamLinkCount(1);
        capabilities.setMaximumOutputStreamLinkCount(1);

        // Questo primo esempio non usa link di reject.
        capabilities.setMinimumRejectLinkCount(0);
        capabilities.setMaximumRejectLinkCount(0);

        // I record vengono trasformati in input, non generati dal Processor.
        capabilities.setIsWaveGenerator(false);

        // Restituiamo a DataStage la descrizione appena impostata.
        return capabilities;
    }

    // DataStage chiama questo metodo per passarci i link configurati nel job.
    @Override
    public boolean validateConfiguration(Configuration configuration, boolean isRuntime)
            throws Exception {

        // Verifichiamo che il job abbia un input e un output, come dichiarato sopra.
        if (configuration.getInputLinkCount() != 1
                || configuration.getStreamOutputLinkCount() != 1) {
            return false;
        }

        // Salviamo i link perché process() li userà per leggere e scrivere i record.
        inputLink = configuration.getInputLink(0);
        outputLink = configuration.getOutputLink(0);

        // Raccogliamo i nomi delle colonne disponibili in input.
        Set<String> inputColumnNames = new HashSet<>();
        inputLink.getColumnMetadata().forEach(column ->
                inputColumnNames.add(column.getName()));

        // Ogni colonna di output deve avere una colonna omonima da cui leggere il valore.
        for (int i = 0; i < outputLink.getColumnCount(); i++) {
            String outputColumnName = outputLink.getColumn(i).getName();
            if (!inputColumnNames.contains(outputColumnName)) {
                return false;
            }
        }

        // La configurazione è compatibile con le regole di copia del Processor.
        return true;
    }

    // DataStage chiama questo metodo quando deve elaborare i record del job.
    @Override
    public void process() throws Exception {
        // Leggiamo un record alla volta; null indica che l'input è terminato.
        InputRecord inputRecord;
        while ((inputRecord = inputLink.readRecord()) != null) {

            // Creiamo un record vuoto con le colonne definite sul link di output.
            OutputRecord outputRecord = outputLink.getOutputRecord();

            // Elaboriamo le colonne di output una alla volta, usando i loro nomi.
            for (int i = 0; i < outputLink.getColumnCount(); i++) {
                String columnName = outputLink.getColumn(i).getName();

                // Leggiamo dalla colonna omonima della riga corrente in input.
                Object value = inputRecord.getValue(columnName);

                // Convertiamo in maiuscolo solo i valori che sono effettivamente stringhe.
                if (value instanceof String) {
                    value = upCaseTransformer.transform((String) value);
                }

                // Assegniamo il valore (trasformato o copiato) al record di output.
                outputRecord.setValue(columnName, value);
            }

            // Inviamo il record completato al successivo stage DataStage.
            outputLink.writeRecord(outputRecord);
        }
    }
}