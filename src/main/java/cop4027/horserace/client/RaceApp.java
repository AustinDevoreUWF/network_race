package cop4027.horserace.client;

import cop4027.horserace.shared.Protocol;
import java.util.List;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

public class RaceApp extends Application {
    private RaceConnection connection;
    private TextField serverHostField;
    private TextField portField;
    private Label statusLabel;
    private Long userId;
    private Label userIdLabel;
    private Label roundPhaseLabel;
    private Label resultLabel;
    private Button connectButton;
    private Button disconnectButton;
    private Button startButton;
    private Button newRaceButton;
    private Button watchButton;

    private final Label[] horseOwnerLabels = new Label[Protocol.HORSE_COUNT];
    private final ProgressBar[] horseProgressBars = new ProgressBar[Protocol.HORSE_COUNT];
    private final Button[] selectHorseButtons = new Button[Protocol.HORSE_COUNT];

    private Protocol.Snapshot currentSnapshot;

    @Override
    public void start(Stage primaryStage) {
        serverHostField = new TextField(Protocol.DEFAULT_HOST);
        portField = new TextField(String.valueOf(Protocol.DEFAULT_PORT));
        connectButton = new Button("Connect");
        disconnectButton = new Button("Disconnect");
        disconnectButton.setDisable(true);

        statusLabel = new Label("Disconnected");
        userIdLabel = new Label("ID: None");
        roundPhaseLabel = new Label("Round: - | Phase: -");
        resultLabel = new Label("");

        startButton = new Button("Start Race");
        newRaceButton = new Button("New Race");
        watchButton = new Button("Watch");
        startButton.setDisable(true);
        newRaceButton.setDisable(true);
        watchButton.setDisable(true);

        connectButton.setOnAction(event -> handleConnect());
        disconnectButton.setOnAction(event -> handleDisconnect());
        startButton.setOnAction(event -> sendRoundRequest("START"));
        newRaceButton.setOnAction(event -> sendRoundRequest("NEW"));
        watchButton.setOnAction(event -> sendRoundRequest("WATCH"));

        HBox connectionBar = new HBox(8,
                new Label("Host:"), serverHostField,
                new Label("Port:"), portField,
                connectButton, disconnectButton);

        HBox actionBar = new HBox(8, startButton, newRaceButton, watchButton);

        VBox root = new VBox(8);
        root.setPadding(new Insets(12));
        root.getChildren().addAll(
                connectionBar,
                userIdLabel,
                statusLabel,
                roundPhaseLabel,
                actionBar,
                resultLabel);

        for (int i = 0; i < Protocol.HORSE_COUNT; i++) {
            int horseNumber = i + 1;
            Label nameLabel = new Label("Horse " + horseNumber);
            horseOwnerLabels[i] = new Label("Available");
            horseProgressBars[i] = new ProgressBar(0.0);
            horseProgressBars[i].setPrefWidth(180);

            Button selectBtn = new Button("Select " + horseNumber);
            selectBtn.setDisable(true);
            selectBtn.setOnAction(event -> handleSelectHorse(horseNumber));
            selectHorseButtons[i] = selectBtn;

            HBox horseRow = new HBox(10, nameLabel, horseProgressBars[i], horseOwnerLabels[i], selectBtn);
            root.getChildren().add(horseRow);
        }

        primaryStage.setScene(new Scene(root, 620, 520));
        primaryStage.setTitle("Horse Race Client");
        primaryStage.show();
    }

    private void handleConnect() {
        if (connection != null) {
            return;
        }

        String rawHost = serverHostField.getText();
        String host = (rawHost == null) ? "" : rawHost.strip();
        if (host.isEmpty()) {
            statusLabel.setText("Enter a Host");
            return;
        }

        String rawPort = portField.getText();
        String portText = (rawPort == null) ? "" : rawPort.strip();
        if (portText.isEmpty()) {
            statusLabel.setText("Enter a Port");
            return;
        }

        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException e) {
            statusLabel.setText("Port must be a number between 1 and 65535");
            return;
        }
        if (port < 1 || port > 65535) {
            statusLabel.setText("Port must be a number between 1 and 65535");
            return;
        }

        statusLabel.setText("Connecting...");
        connectButton.setDisable(true);

        RaceConnection newConnection = new RaceConnection(host, port, new RaceConnection.Listener() {
            @Override
            public void onMessage(Protocol.Message message) {
                Platform.runLater(() -> handleMessage(message));
            }

            @Override
            public void onClosed(String status) {
                Platform.runLater(() -> handleConnectionClosed(status));
            }
        });

        connection = newConnection;
        newConnection.start();
    }

    private void handleDisconnect() {
        if (connection != null) {
            statusLabel.setText("Disconnecting...");
            connection.send(new Protocol.Disconnect());
            connection.close();
        }
    }

    private void handleConnectionClosed(String status) {
        connection = null;
        userId = null;
        currentSnapshot = null;

        connectButton.setDisable(false);
        disconnectButton.setDisable(true);
        startButton.setDisable(true);
        newRaceButton.setDisable(true);
        watchButton.setDisable(true);

        userIdLabel.setText("ID: None");
        roundPhaseLabel.setText("Round: - | Phase: -");
        resultLabel.setText("");
        statusLabel.setText(status != null ? status : "Disconnected");

        for (int i = 0; i < Protocol.HORSE_COUNT; i++) {
            horseOwnerLabels[i].setText("Available");
            horseProgressBars[i].setProgress(0.0);
            selectHorseButtons[i].setDisable(true);
        }
    }

    private void handleMessage(Protocol.Message message) {
        if (message == null) {
            return;
        }
        switch (message) {
            case Protocol.Feedback fb -> handleFeedback(fb);
            case Protocol.Identity id -> handleIdentity(id);
            case Protocol.Snapshot snap -> handleSnapshot(snap);
        }
    }

    private void handleFeedback(Protocol.Feedback fb) {
        if (fb != null && statusLabel != null) {
            statusLabel.setText(fb.text());
        }
    }

    private void handleIdentity(Protocol.Identity id) {
        if (id == null) {
            return;
        }
        this.userId = id.clientId();
        disconnectButton.setDisable(false);
        if (userIdLabel != null) {
            userIdLabel.setText("ID: " + Protocol.clientName(this.userId));
        }
    }

    private void handleSnapshot(Protocol.Snapshot snap) {
        if (snap == null || !snap.isNewerThan(currentSnapshot)) {
            return;
        }
        currentSnapshot = snap;

        long activeUserId = (this.userId == null) ? 0L : this.userId;
        int myHorse = currentSnapshot.selectedHorse(activeUserId);
        boolean isSpectator = myHorse == 0;

        long round = currentSnapshot.round();
        Protocol.Phase phase = currentSnapshot.phase();
        int countdown = currentSnapshot.countdownSeconds();

        String countdownSuffix = (phase == Protocol.Phase.WAITING && countdown >= 0)
                ? " | Countdown: " + countdown + "s"
                : "";
        String roleSuffix = isSpectator ? " | Watching" : " | Horse " + myHorse;
        roundPhaseLabel.setText("Round " + round + " | " + phase + countdownSuffix + roleSuffix);

        List<Protocol.Horse> horses = currentSnapshot.horses();
        for (int i = 0; i < Protocol.HORSE_COUNT; i++) {
            int horseNumber = i + 1;
            Protocol.Horse eachHorse = horses.get(i);
            long ownerId = eachHorse.owner();
            int pos = eachHorse.position();

            boolean ownedByMe = activeUserId != 0 && ownerId == activeUserId;
            boolean isAvailable = ownerId == 0;

            String ownerText = isAvailable
                    ? "Available"
                    : Protocol.clientName(ownerId) + (ownedByMe ? " (You)" : "");
            horseOwnerLabels[i].setText(ownerText + " (" + pos + "/" + Protocol.FINISH_POSITION + ")");
            horseProgressBars[i].setProgress((double) pos / Protocol.FINISH_POSITION);

            boolean canSelect = connection != null
                    && phase == Protocol.Phase.WAITING
                    && isAvailable
                    && isSpectator;
            selectHorseButtons[i].setDisable(!canSelect);
            selectHorseButtons[i].setText(ownedByMe ? "Selected" : "Select " + horseNumber);
        }

        boolean canActOnRound = connection != null;
        startButton.setDisable(!canActOnRound || phase != Protocol.Phase.WAITING);
        newRaceButton.setDisable(!canActOnRound || phase != Protocol.Phase.FINISHED);
        watchButton.setDisable(!canActOnRound || phase == Protocol.Phase.RUNNING);

        Protocol.Result result = currentSnapshot.result();
        if (result != null) {
            resultLabel.setText(result.outcomeText() + " " + result.timeText());
        } else {
            resultLabel.setText("");
        }
    }

    private void handleSelectHorse(int horseNumber) {
        if (connection == null || currentSnapshot == null) {
            return;
        }
        connection.send(new Protocol.Select(currentSnapshot.round(), horseNumber));
    }

    private void sendRoundRequest(String command) {
        if (connection == null || currentSnapshot == null) {
            return;
        }
        long round = currentSnapshot.round();
        Protocol.RoundRequest request = switch (command) {
            case "START" -> new Protocol.Start(round);
            case "NEW" -> new Protocol.NewRace(round);
            case "WATCH" -> new Protocol.Watch(round);
            default -> null;
        };
        if (request != null) {
            connection.send(request);
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}