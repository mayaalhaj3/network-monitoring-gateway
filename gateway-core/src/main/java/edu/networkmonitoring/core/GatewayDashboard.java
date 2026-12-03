package edu.networkmonitoring.core;

import com.google.gson.JsonObject;

import javax.swing.plaf.basic.BasicScrollBarUI;
import javax.swing.plaf.basic.BasicSplitPaneUI;
import javax.swing.plaf.basic.BasicSplitPaneDivider;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.TableRowSorter;
import javax.swing.text.DefaultCaret;

import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

public final class GatewayDashboard extends JFrame {

    private static final Color BG = new Color(11, 17, 27);
    private static final Color CARD = new Color(18, 27, 40);
    private static final Color FIELD = new Color(13, 21, 33);
    private static final Color BORDER = new Color(37, 51, 70);
    private static final Color TEXT = new Color(231, 238, 248);
    private static final Color MUTED = new Color(138, 155, 179);
    private static final Color ACCENT = new Color(94, 234, 212);
    private static final Color BLUE = new Color(115, 174, 255);
    private static final Color AMBER = new Color(246, 199, 107);
    private static final Color RED = new Color(251, 128, 139);
    private static final Color SELECTED = new Color(28, 57, 65);

    private static final DateTimeFormatter CLOCK =
            DateTimeFormatter.ofPattern("HH:mm:ss")
                    .withZone(ZoneId.systemDefault());

    private final Engine engine;
    private final Runnable stopGateway;

    private final DeviceModel deviceModel = new DeviceModel();
    private final JTable table = new JTable(deviceModel);
    private final TableRowSorter<DeviceModel> sorter =
            new TableRowSorter<>(deviceModel);

    private final JTextField search = new JTextField();
    private final JComboBox<String> stateFilter = new JComboBox<>(
            new String[]{
                    "ALL STATES",
                    "ONLINE",
                    "OFFLINE",
                    "DISCONNECTED",
                    "REGISTERING"
            }
    );

    private final JLabel onlineValue = label("0", 30, ACCENT);
    private final JLabel connectionsValue = label("0", 30, BLUE);
    private final JLabel receivedValue = label("0", 30, TEXT);
    private final JLabel errorsValue = label("0", 30, ACCENT);

    private final JLabel modelLabel = label("GATEWAY", 12, ACCENT);
    private final JLabel rowCount = label("Waiting for devices...", 11, MUTED);
    private final JLabel feedback = label(  "Live monitoring. Select a device to send a command.",11, MUTED );
    private final JLabel runtime = label("", 11, MUTED);

    private final JLabel deviceId = label("Select a device", 22, TEXT);
    private final JLabel deviceName = label("Device details will appear here.", 12, MUTED);
    private final JLabel deviceState = label("NO SELECTION", 11, MUTED);

    private final JLabel cpuValue = label("--", 13, TEXT);
    private final JLabel memoryValue = label("--", 13, TEXT);
    private final JLabel rxValue = label("--", 12, TEXT);
    private final JLabel txValue = label("--", 12, TEXT);

    private final Meter cpuMeter = new Meter(ACCENT);
    private final Meter memoryMeter = new Meter(BLUE);

    private final JTextArea connectionInfo = textArea(3);
    private final JTextArea alertInfo = textArea(3);
    private final JTextArea activity = textArea(5);

    private final JButton statusButton =
            button("Request status", new Color(24, 66, 65), ACCENT);

    private final JButton restartButton =
            button("Reset simulation", new Color(57, 45, 28), AMBER);

    private final JButton stopButton =
            button("Stop gateway", new Color(57, 30, 40), RED);

    private final javax.swing.Timer refreshTimer;

    private long eventCursor;
    private boolean refreshInFlight;
    private boolean commandInFlight;
    private boolean closing;

    private record Sample(
            JsonObject stats,
            List<Engine.View> devices,
            List<Engine.UiEvent> events
    ) {
    }

    public static void open(Engine engine, Runnable stopGateway) {
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println(
                    "GUI_UNAVAILABLE: no graphical display. Console remains available."
            );
            return;
        }

        SwingUtilities.invokeLater(() -> {
            if (engine.managementStopped()) {
                return;
            }

            installTheme();

            GatewayDashboard dashboard =
                    new GatewayDashboard(engine, stopGateway);

            dashboard.setVisible(true);
            dashboard.refresh();
        });
    }

    private GatewayDashboard(Engine engine, Runnable stopGateway) {
        super("Obsidian | Network Monitoring Gateway");

        this.engine = engine;
        this.stopGateway = stopGateway;

        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        setMinimumSize(new Dimension(1040, 720));

        Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
        setSize(
                Math.min(1400, screen.width - 60),
                Math.min(900, screen.height - 80)
        );

        JPanel root = new JPanel(new BorderLayout(0, 18));
        root.setBackground(BG);
        root.setBorder(new EmptyBorder(22, 24, 16, 24));

        root.add(buildHeader(), BorderLayout.NORTH);

        JSplitPane workspace = new JSplitPane(
                JSplitPane.HORIZONTAL_SPLIT,
                buildDeviceTable(),
                buildInspector()
        );

        workspace.setResizeWeight(0.73);
        workspace.setDividerSize(8);
        workspace.setBorder(null);
        workspace.setBackground(BG);
        styleDivider(workspace);

        JSplitPane main = new JSplitPane(
                JSplitPane.VERTICAL_SPLIT,
                workspace,
                buildActivity()
        );

        main.setResizeWeight(0.78);
        main.setDividerSize(10);
        main.setBorder(null);
        main.setBackground(BG);
        styleDivider(main);

        root.add(main, BorderLayout.CENTER);

        JPanel footer = transparent(new BorderLayout(12, 0));
        footer.add(feedback, BorderLayout.CENTER);
        footer.add(runtime, BorderLayout.EAST);

        root.add(footer, BorderLayout.SOUTH);

        setContentPane(root);
        SwingUtilities.invokeLater(() -> {
        workspace.setDividerLocation(0.72);
         main.setDividerLocation(0.76);
         });

        refreshTimer = new javax.swing.Timer(800, e -> refresh());
        refreshTimer.start();

        statusButton.addActionListener(e -> sendCommand("GET_STATUS"));
        restartButton.addActionListener(e -> sendCommand("RESTART_SIMULATION"));
        stopButton.addActionListener(e -> stop());

        stopButton.setToolTipText("Stop the server and close this window.");
        restartButton.setToolTipText(
                "Reset the selected simulated device. This does not restart your computer."
        );

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                stop();
            }
        });

        renderSelection();
        setLocationRelativeTo(null);
    }

    private JPanel buildHeader() {
        JPanel header = transparent(new BorderLayout(0, 20));

        JPanel titleArea = transparent(new BorderLayout(12, 0));
       JPanel titles = transparent(null);
titles.setLayout(new BoxLayout(titles, BoxLayout.Y_AXIS));

JLabel brand = label("OBSIDIAN  /  NETWORK CONTROL", 11, ACCENT);
JLabel heading = label("Gateway overview", 28, TEXT);
JLabel description = label(
        "Live device monitoring, connection health and remote commands.",
        12,
        MUTED
);

brand.setAlignmentX(Component.LEFT_ALIGNMENT);
heading.setAlignmentX(Component.LEFT_ALIGNMENT);
description.setAlignmentX(Component.LEFT_ALIGNMENT);

titles.add(brand);
titles.add(Box.createVerticalStrut(8));
titles.add(heading);
titles.add(Box.createVerticalStrut(6));
titles.add(description);

        JPanel controls = transparent(new FlowLayout(FlowLayout.RIGHT, 14, 8));

        modelLabel.setBorder(new EmptyBorder(10, 12, 10, 12));

        controls.add(modelLabel);
        controls.add(stopButton);

        titleArea.add(titles, BorderLayout.CENTER);
        titleArea.add(controls, BorderLayout.EAST);

        header.add(titleArea, BorderLayout.NORTH);

        JPanel cards = transparent(new GridLayout(1, 4, 14, 0));

        cards.add(statCard(
                "ONLINE DEVICES",
                onlineValue,
                "Devices with a current heartbeat"
        ));

        cards.add(statCard(
                "ACTIVE CONNECTIONS",
                connectionsValue,
                "Open TCP connections"
        ));

        cards.add(statCard(
                "MESSAGES RECEIVED",
                receivedValue,
                "Total incoming messages"
        ));

        cards.add(statCard(
                "PROTOCOL ERRORS",
                errorsValue,
                "Rejected or malformed messages"
        ));

        header.add(cards, BorderLayout.SOUTH);
        return header;
    }

    private JPanel statCard(String title, JLabel value, String description) {
        JPanel panel = card(new BorderLayout(0, 7), 16);

        panel.add(label(title, 10, MUTED), BorderLayout.NORTH);
        panel.add(value, BorderLayout.CENTER);
        panel.add(label(description, 10, MUTED), BorderLayout.SOUTH);

        return panel;
    }

    private JPanel buildDeviceTable() {
        JPanel panel = card(new BorderLayout(0, 14), 16);
        panel.setMinimumSize(new Dimension(520, 360));

        JPanel top = transparent(new BorderLayout(12, 0));

        JPanel title = transparent(new GridLayout(2, 1, 0, 4));
        title.add(label("Device registry", 17, TEXT));
        title.add(label("Select a row to inspect and control a device.", 11, MUTED));

        JPanel filters = transparent(new FlowLayout(FlowLayout.RIGHT, 8, 0));

        search.setPreferredSize(new Dimension(155, 34));
        search.setBackground(FIELD);
        search.setForeground(TEXT);
        search.setCaretColor(ACCENT);
        search.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER),
                new EmptyBorder(6, 9, 6, 9)
        ));
        search.setToolTipText("Search by device ID or device name.");

        stateFilter.setPreferredSize(new Dimension(145, 34));
        stateFilter.setBackground(FIELD);
        stateFilter.setForeground(TEXT);

        filters.add(search);
        filters.add(stateFilter);

        top.add(title, BorderLayout.CENTER);
        top.add(filters, BorderLayout.EAST);

        panel.add(top, BorderLayout.NORTH);

        table.setRowSorter(sorter);
        table.setRowHeight(43);
        table.setBackground(CARD);
        table.setForeground(TEXT);
        table.setSelectionBackground(SELECTED);
        table.setSelectionForeground(TEXT);
        table.setShowGrid(false);
        table.setIntercellSpacing(new Dimension(0, 1));
        table.setFillsViewportHeight(true);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setFont(font(12, Font.PLAIN));

        table.setDefaultRenderer(Object.class, new DeviceRenderer());
        table.setDefaultRenderer(Double.class, new DeviceRenderer());
        table.setDefaultRenderer(Long.class, new DeviceRenderer());

        table.getTableHeader().setReorderingAllowed(false);
        table.getTableHeader().setPreferredSize(new Dimension(0, 35));

        DefaultTableCellRenderer headerRenderer = new DefaultTableCellRenderer();
        headerRenderer.setBackground(FIELD);
        headerRenderer.setForeground(MUTED);
        headerRenderer.setFont(font(10, Font.BOLD));
        headerRenderer.setBorder(new EmptyBorder(8, 9, 8, 9));

        table.getTableHeader().setDefaultRenderer(headerRenderer);

        int[] widths = {125, 140, 120, 75, 85, 100, 100};

        for (int i = 0; i < widths.length; i++) {
            table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        }

        table.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                renderSelection();
            }
        });

        search.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                filter();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                filter();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                filter();
            }
        });

        stateFilter.addActionListener(e -> filter());

        panel.add(scroll(table), BorderLayout.CENTER);
        panel.add(rowCount, BorderLayout.SOUTH);

        return panel;
    }

    private JPanel buildInspector() {
        JPanel panel = card(new BorderLayout(0, 15), 18);
        panel.setMinimumSize(new Dimension(280, 360));
        panel.setPreferredSize(new Dimension(305, 470));

        JPanel body = transparent(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();

        c.gridx = 0;
        c.weightx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.anchor = GridBagConstraints.NORTHWEST;
        c.insets = new Insets(0, 0, 10, 0);

        int row = 0;

        addRow(body, c, row++, label("DEVICE INSPECTOR", 10, MUTED));
        addRow(body, c, row++, deviceId);
        addRow(body, c, row++, deviceName);
        addRow(body, c, row++, deviceState);

        addRow(body, c, row++, infoLine("CPU usage", cpuValue));
        addRow(body, c, row++, cpuMeter);

        addRow(body, c, row++, infoLine("Memory usage", memoryValue));
        addRow(body, c, row++, memoryMeter);

        addRow(body, c, row++, infoLine("Bytes received", rxValue));
        addRow(body, c, row++, infoLine("Bytes sent", txValue));

        addRow(body, c, row++, connectionInfo);
        addRow(body, c, row++, label("LAST REPORTED ALERT", 10, MUTED));

        alertInfo.setForeground(AMBER);
        addRow(body, c, row++, alertInfo);

        c.gridy = row;
        c.weighty = 1;
        body.add(Box.createVerticalGlue(), c);

        JPanel actions = transparent(new GridLayout(2, 1, 0, 8));
        actions.add(statusButton);
        actions.add(restartButton);

        panel.add(scroll(body), BorderLayout.CENTER);
        panel.add(actions, BorderLayout.SOUTH);

        return panel;
    }

    private JPanel buildActivity() {
        JPanel panel = card(new BorderLayout(0, 10), 15);
        panel.setMinimumSize(new Dimension(100, 110));
        panel.setPreferredSize(new Dimension(100, 165));

        JPanel heading = transparent(new BorderLayout());

        heading.add(label("Activity stream", 15, TEXT), BorderLayout.WEST);
        heading.add(
                label("Registrations  /  alerts  /  command results", 10, MUTED),
                BorderLayout.EAST
        );

        activity.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        activity.setForeground(new Color(174, 196, 220));

        ((DefaultCaret) activity.getCaret()).setUpdatePolicy(
                DefaultCaret.NEVER_UPDATE
        );

        panel.add(heading, BorderLayout.NORTH);
        panel.add(scroll(activity), BorderLayout.CENTER);

        return panel;
    }

    private void refresh() {
        if (closing) {
            return;
        }

        if (engine.managementStopped()) {
            closing = true;
            refreshTimer.stop();
            dispose();
            return;
        }

        if (refreshInFlight) {
            return;
        }

        refreshInFlight = true;
        long cursor = eventCursor;

        new SwingWorker<Sample, Void>() {
            @Override
            protected Sample doInBackground() {
                return new Sample(
                        engine.snapshot(),
                        engine.deviceViews(),
                        engine.uiEventsAfter(cursor)
                );
            }

            @Override
            protected void done() {
                try {
                    if (!closing) {
                        apply(get());
                    }
                } catch (Exception e) {
                    showFeedback("Refresh failed: " + errorMessage(e), RED);
                } finally {
                    refreshInFlight = false;
                }
            }
        }.execute();
    }

    private void apply(Sample sample) {
        JsonObject s = sample.stats();

        onlineValue.setText(number(s, "onlineDevices"));
        connectionsValue.setText(number(s, "activeConnections"));
        receivedValue.setText(number(s, "messagesReceived"));
        errorsValue.setText(number(s, "protocolErrors"));

        errorsValue.setForeground(
                s.get("protocolErrors").getAsLong() == 0 ? ACCENT : RED
        );

        modelLabel.setText(
                "MODEL  /  " + s.get("model").getAsString().toUpperCase(Locale.ROOT)
        );

        long seconds = s.get("uptimeMs").getAsLong() / 1000;

        runtime.setText(String.format(
                Locale.US,
                "Uptime %02d:%02d:%02d   |   Heap %.1f MiB   |   Platform threads %d",
                seconds / 3600,
                (seconds / 60) % 60,
                seconds % 60,
                s.get("heapUsedBytes").getAsLong() / 1048576.0,
                s.get("platformThreads").getAsInt()
        ));

        Engine.View selected = selectedDevice();
        String selectedId = selected == null ? null : selected.deviceId();

        deviceModel.replace(sample.devices());

        if (selectedId != null) {
            for (int i = 0; i < deviceModel.getRowCount(); i++) {
                if (selectedId.equals(deviceModel.rows.get(i).deviceId())) {
                    int visibleRow = table.convertRowIndexToView(i);

                    if (visibleRow >= 0) {
                        table.setRowSelectionInterval(visibleRow, visibleRow);
                    }

                    break;
                }
            }
        }

        if (table.getSelectedRow() < 0 && table.getRowCount() > 0) {
            table.setRowSelectionInterval(0, 0);
        }

        updateRowCount();
        renderSelection();

        for (Engine.UiEvent event : sample.events()) {
            activity.append(
                    CLOCK.format(Instant.ofEpochMilli(event.timestamp()))
                            + "  " + event.type()
                            + "  " + event.payload() + "\n"
            );

            eventCursor = Math.max(eventCursor, event.number());
        }

        if (activity.getDocument().getLength() > 60_000) {
            String text = activity.getText();
            activity.setText(text.substring(text.length() - 50_000));
        }

        if (!sample.events().isEmpty()) {
            activity.setCaretPosition(activity.getDocument().getLength());
        }
    }

    private void filter() {
        String query = search.getText().trim().toLowerCase(Locale.ROOT);
        String state = String.valueOf(stateFilter.getSelectedItem());

        sorter.setRowFilter(new RowFilter<>() {
            @Override
            public boolean include(
                    Entry<? extends DeviceModel, ? extends Integer> entry
            ) {
                Engine.View v = deviceModel.rows.get(entry.getIdentifier());

                boolean matchesText = (
                        v.deviceId() + " " + v.deviceName()
                ).toLowerCase(Locale.ROOT).contains(query);

                boolean matchesState =
                        state.equals("ALL STATES") || state.equals(v.state());

                return matchesText && matchesState;
            }
        });

        updateRowCount();
        renderSelection();
    }

    private void updateRowCount() {
        int visible = table.getRowCount();
        int total = deviceModel.getRowCount();

        rowCount.setText(total == 0
                ? "No devices yet. Start the device simulator to populate this view."
                : visible + " shown / " + total
                    + " known devices   |   Disconnected devices remain in the registry.");
    }

    private Engine.View selectedDevice() {
        int selected = table.getSelectedRow();

        if (selected < 0) {
            return null;
        }

        int index = table.convertRowIndexToModel(selected);

        return index < deviceModel.rows.size()
                ? deviceModel.rows.get(index)
                : null;
    }

    private void renderSelection() {
        Engine.View v = selectedDevice();

        boolean canCommand = v != null
                && "ONLINE".equals(v.state())
                && !commandInFlight
                && !closing;

        statusButton.setEnabled(canCommand);
        restartButton.setEnabled(canCommand);

        if (v == null) {
            deviceId.setText("Select a device");
            deviceName.setText("Device details will appear here.");
            deviceState.setText("NO SELECTION");
            deviceState.setForeground(MUTED);

            cpuValue.setText("--");
            memoryValue.setText("--");
            rxValue.setText("--");
            txValue.setText("--");

            cpuMeter.setValue(null);
            memoryMeter.setValue(null);

            connectionInfo.setText("");
            alertInfo.setText("No device selected.");
            return;
        }

        deviceId.setText(v.deviceId());
        deviceName.setText(v.deviceName());
        deviceName.setToolTipText(v.deviceName());

        deviceState.setText(v.state());
        deviceState.setForeground(stateColor(v.state()));

        var metrics = v.metrics();

        cpuValue.setText(metrics == null ? "--" : percent(metrics.cpuUsage()));
        memoryValue.setText(metrics == null ? "--" : percent(metrics.memoryUsage()));

        cpuMeter.setValue(metrics == null ? null : metrics.cpuUsage());
        memoryMeter.setValue(metrics == null ? null : metrics.memoryUsage());

        rxValue.setText(metrics == null ? "--" : grouped(metrics.bytesReceived()));
        txValue.setText(metrics == null ? "--" : grouped(metrics.bytesSent()));

        String reason = v.reason() == null || v.reason().isBlank()
                ? "None"
                : v.reason();

        connectionInfo.setText(
                "Last activity: "
                        + CLOCK.format(Instant.ofEpochMilli(v.lastSeen()))
                        + "\nConnection: #" + v.connectionId()
                        + "\nReason: " + reason
        );

        var alert = v.alert();

        alertInfo.setText(alert == null
                ? "No alerts received for this connection."
                : alert.code() + " / " + alert.severity()
                    + "\n" + alert.message());

        
    }

    private void sendCommand(String command) {
        Engine.View selected = selectedDevice();

        if (selected == null || commandInFlight || closing) {
            return;
        }

        String id = selected.deviceId();

        commandInFlight = true;
        renderSelection();
        showFeedback("Submitting " + command + " to " + id + "...", BLUE);

        new SwingWorker<Void, Void>() {
            @Override
            protected Void doInBackground() {
                engine.command(id, command);
                return null;
            }

            @Override
            protected void done() {
                try {
                    get();

                    showFeedback(
                            "Request submitted for " + id
                                    + ". Check Activity for ACK or timeout.",
                            ACCENT
                    );
                } catch (Exception e) {
                    showFeedback(errorMessage(e), RED);
                } finally {
                    commandInFlight = false;
                    renderSelection();
                    refresh();
                }
            }
        }.execute();
    }

    private void stop() {
        if (closing) {
            return;
        }

        closing = true;
        refreshTimer.stop();

        stopButton.setEnabled(false);
        statusButton.setEnabled(false);
        restartButton.setEnabled(false);

        showFeedback("Stopping gateway and closing connections...", AMBER);

        new SwingWorker<Void, Void>() {
            @Override
            protected Void doInBackground() {
                stopGateway.run();
                return null;
            }

            @Override
            protected void done() {
                try {
                    get();
                    dispose();
                } catch (Exception e) {
                    closing = false;
                    stopButton.setEnabled(true);
                    refreshTimer.start();
                    renderSelection();
                    showFeedback("Could not stop: " + errorMessage(e), RED);
                }
            }
        }.execute();
    }

    private void showFeedback(String message, Color color) {
        feedback.setText(message);
        feedback.setToolTipText(message);
        feedback.setForeground(color);
    }

    private static String errorMessage(Exception e) {
        Throwable cause = e.getCause() == null ? e : e.getCause();
        return cause.getMessage() == null
                ? cause.getClass().getSimpleName()
                : cause.getMessage();
    }

    private static String number(JsonObject object, String key) {
        return grouped(object.get(key).getAsLong());
    }

    private static String grouped(long value) {
        return String.format(Locale.US, "%,d", value);
    }

    private static String percent(double value) {
        return String.format(Locale.US, "%.1f%%", value);
    }

    private static Color stateColor(String state) {
        return switch (state) {
            case "ONLINE" -> ACCENT;
            case "OFFLINE" -> AMBER;
            case "DISCONNECTED" -> RED;
            default -> BLUE;
        };
    }

    private static Font font(int size, int style) {
        return new Font("Segoe UI", style, size);
    }

    private static JLabel label(String text, int size, Color color) {
        JLabel label = new JLabel(text);
        label.putClientProperty("html.disable", Boolean.TRUE);
        label.setForeground(color);
        label.setFont(font(size, size >= 15 ? Font.BOLD : Font.PLAIN));
        return label;
    }

    private static JPanel transparent(LayoutManager layout) {
        JPanel panel = new JPanel(layout);
        panel.setOpaque(false);
        return panel;
    }

    private static JPanel card(LayoutManager layout, int padding) {
        JPanel panel = new JPanel(layout) {
            @Override
            protected void paintComponent(Graphics graphics) {
                Graphics2D g = (Graphics2D) graphics.create();

                g.setRenderingHint(
                        RenderingHints.KEY_ANTIALIASING,
                        RenderingHints.VALUE_ANTIALIAS_ON
                );

                g.setColor(CARD);
                g.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 20, 20);

                g.setColor(BORDER);
                g.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 20, 20);

                g.dispose();
                super.paintComponent(graphics);
            }
        };

        panel.setOpaque(false);
        panel.setBorder(new EmptyBorder(padding, padding, padding, padding));

        return panel;
    }

    private static JPanel infoLine(String name, JLabel value) {
        JPanel line = transparent(new BorderLayout(8, 0));
        line.add(label(name, 12, MUTED), BorderLayout.WEST);
        line.add(value, BorderLayout.EAST);
        return line;
    }

    private static void addRow(
            JPanel panel,
            GridBagConstraints constraints,
            int row,
            Component component
    ) {
        constraints.gridy = row;
        panel.add(component, constraints);
    }

    private static JTextArea textArea(int rows) {
        JTextArea area = new JTextArea(rows, 20);

        area.setEditable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setBackground(CARD);
        area.setForeground(MUTED);
        area.setFont(font(11, Font.PLAIN));
        area.setBorder(null);
        area.setSelectionColor(SELECTED);
       DefaultCaret caret = (DefaultCaret) area.getCaret();
       caret.setUpdatePolicy(DefaultCaret.NEVER_UPDATE);
        return area;
    }

  private static JScrollPane scroll(Component component) {
    JScrollPane pane = new JScrollPane(component);

    pane.setBorder(BorderFactory.createEmptyBorder());
    pane.setViewportBorder(BorderFactory.createEmptyBorder());
    pane.setBackground(CARD);
    pane.getViewport().setBackground(CARD);

    styleScrollBar(pane.getVerticalScrollBar());
    styleScrollBar(pane.getHorizontalScrollBar());

    pane.getVerticalScrollBar().setUnitIncrement(20);
    pane.getVerticalScrollBar().setPreferredSize(new Dimension(10, 0));
    pane.getHorizontalScrollBar().setPreferredSize(new Dimension(0, 10));

    JPanel corner = new JPanel();
    corner.setBackground(CARD);
    pane.setCorner(JScrollPane.LOWER_RIGHT_CORNER, corner);

    return pane;
}
    private static void styleScrollBar(JScrollBar bar) {
    bar.setBorder(BorderFactory.createEmptyBorder());
    bar.setBackground(CARD);

    bar.setUI(new BasicScrollBarUI() {
        private JButton emptyButton() {
            JButton button = new JButton();
            Dimension zero = new Dimension(0, 0);

            button.setPreferredSize(zero);
            button.setMinimumSize(zero);
            button.setMaximumSize(zero);
            button.setBorder(null);
            button.setFocusable(false);

            return button;
        }

        @Override
        protected JButton createDecreaseButton(int orientation) {
            return emptyButton();
        }

        @Override
        protected JButton createIncreaseButton(int orientation) {
            return emptyButton();
        }

        @Override
        protected void paintTrack(
                Graphics graphics,
                JComponent component,
                Rectangle bounds
        ) {
            graphics.setColor(CARD);
            graphics.fillRect(
                    bounds.x,
                    bounds.y,
                    bounds.width,
                    bounds.height
            );
        }

        @Override
        protected void paintThumb(
                Graphics graphics,
                JComponent component,
                Rectangle bounds
        ) {
            if (!component.isEnabled() || bounds.isEmpty()) {
                return;
            }

            Graphics2D g = (Graphics2D) graphics.create();

            g.setRenderingHint(
                    RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON
            );

            g.setColor(
                    isThumbRollover()
                            ? new Color(79, 110, 135)
                            : new Color(49, 68, 89)
            );

            g.fillRoundRect(
                    bounds.x + 2,
                    bounds.y + 2,
                    Math.max(1, bounds.width - 4),
                    Math.max(1, bounds.height - 4),
                    8,
                    8
            );

            g.dispose();
        }
    });
}

private static void styleDivider(JSplitPane pane) {
    pane.setUI(new BasicSplitPaneUI() {
        @Override
        public BasicSplitPaneDivider createDefaultDivider() {
            return new BasicSplitPaneDivider(this) {
                @Override
                public void paint(Graphics graphics) {
                    graphics.setColor(BG);
                    graphics.fillRect(0, 0, getWidth(), getHeight());

                    graphics.setColor(BORDER);

                    if (pane.getOrientation()
                            == JSplitPane.HORIZONTAL_SPLIT) {
                        graphics.fillRoundRect(
                                (getWidth() - 2) / 2,
                                Math.max(0, (getHeight() - 36) / 2),
                                2,
                                36,
                                2,
                                2
                        );
                    } else {
                        graphics.fillRoundRect(
                                Math.max(0, (getWidth() - 36) / 2),
                                (getHeight() - 2) / 2,
                                36,
                                2,
                                2,
                                2
                        );
                    }
                }
            };
        }
    });

    pane.setBorder(BorderFactory.createEmptyBorder());
    pane.setBackground(BG);
    pane.setDividerSize(10);
    pane.setContinuousLayout(true);
}
    private static JButton button(String text, Color background, Color foreground) {
        JButton button = new JButton(text) {
            @Override
            protected void paintComponent(Graphics graphics) {
                Graphics2D g = (Graphics2D) graphics.create();

                g.setRenderingHint(
                        RenderingHints.KEY_ANTIALIASING,
                        RenderingHints.VALUE_ANTIALIAS_ON
                );

                Color fill = isEnabled()
                        ? getModel().isRollover() ? background.brighter() : background
                        : CARD;

                g.setColor(fill);
                g.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 12, 12);

                g.setColor(hasFocus() ? ACCENT : BORDER);
                g.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 12, 12);

                g.dispose();
                super.paintComponent(graphics);
            }
        };

        button.setForeground(foreground);
        button.setFont(font(12, Font.BOLD));
        button.setBorder(new EmptyBorder(11, 15, 11, 15));

        button.setContentAreaFilled(false);
        button.setBorderPainted(false);
        button.setFocusPainted(false);
        button.setRolloverEnabled(true);
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));

        return button;
    }

    private static void installTheme() {
        UIManager.put("Panel.background", CARD);
        UIManager.put("Label.foreground", TEXT);
        UIManager.put("Button.disabledText", MUTED);

        UIManager.put("ComboBox.background", FIELD);
        UIManager.put("ComboBox.foreground", TEXT);
        UIManager.put("ComboBox.selectionBackground", SELECTED);
        UIManager.put("ComboBox.selectionForeground", TEXT);

        UIManager.put("ScrollBar.background", CARD);
        UIManager.put("ScrollBar.thumb", BORDER);
        UIManager.put("ScrollBar.thumbDarkShadow", BORDER);
        UIManager.put("ScrollBar.thumbHighlight", BORDER);
        UIManager.put("ScrollBar.thumbShadow", BORDER);
        UIManager.put("ScrollBar.track", CARD);

        UIManager.put("SplitPane.background", BG);
        UIManager.put("SplitPaneDivider.draggingColor", BORDER);

        UIManager.put("ToolTip.background", FIELD);
        UIManager.put("ToolTip.foreground", TEXT);
        UIManager.put("ToolTip.border", BorderFactory.createLineBorder(BORDER));
    }

    private static final class Meter extends JComponent {
        private final Color color;
        private Double value;

        private Meter(Color color) {
            this.color = color;
            setPreferredSize(new Dimension(100, 8));
        }

        private void setValue(Double value) {
            this.value = value;
            repaint();
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            Graphics2D g = (Graphics2D) graphics.create();

            g.setRenderingHint(
                    RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON
            );

            g.setColor(BORDER);
            g.fillRoundRect(0, 0, getWidth(), getHeight(), 8, 8);

            if (value != null && value > 0) {
                int width = (int) Math.round(
                        getWidth() * Math.min(100, Math.max(0, value)) / 100.0
                );

                g.setPaint(new GradientPaint(
                        0, 0, color.darker(),
                        getWidth(), 0, color
                ));

                g.fillRoundRect(0, 0, width, getHeight(), 8, 8);
            }

            g.dispose();
        }
    }

    private static final class DeviceModel extends AbstractTableModel {
        private final String[] columns = {
                "DEVICE ID", "NAME", "STATE",
                "CPU", "MEMORY", "RX BYTES", "TX BYTES"
        };

        private List<Engine.View> rows = List.of();

        private void replace(List<Engine.View> rows) {
            this.rows = List.copyOf(rows);
            fireTableDataChanged();
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return columns.length;
        }

        @Override
        public String getColumnName(int column) {
            return columns[column];
        }

        @Override
        public Class<?> getColumnClass(int column) {
            return switch (column) {
                case 3, 4 -> Double.class;
                case 5, 6 -> Long.class;
                default -> String.class;
            };
        }

        @Override
        public Object getValueAt(int row, int column) {
            Engine.View v = rows.get(row);
            var metrics = v.metrics();

            return switch (column) {
                case 0 -> v.deviceId();
                case 1 -> v.deviceName();
                case 2 -> v.state();
                case 3 -> metrics == null ? null : metrics.cpuUsage();
                case 4 -> metrics == null ? null : metrics.memoryUsage();
                case 5 -> metrics == null ? null : metrics.bytesReceived();
                case 6 -> metrics == null ? null : metrics.bytesSent();
                default -> "";
            };
        }
    }

    private static final class DeviceRenderer extends DefaultTableCellRenderer {
        private DeviceRenderer() {
            putClientProperty("html.disable", Boolean.TRUE);
        }

        @Override
        public Component getTableCellRendererComponent(
                JTable table,
                Object value,
                boolean selected,
                boolean focused,
                int row,
                int column
        ) {
            super.getTableCellRendererComponent(
                    table, value, selected, focused, row, column
            );

            int modelColumn = table.convertColumnIndexToModel(column);

            setBackground(selected ? SELECTED : CARD);
            setForeground(TEXT);
            setBorder(new EmptyBorder(0, 9, 0, 9));
            setFont(font(12, Font.PLAIN));
            setHorizontalAlignment(modelColumn >= 3 ? RIGHT : LEFT);

            if (value == null) {
                setText("--");
                setForeground(MUTED);
            } else if (modelColumn == 2) {
                setForeground(stateColor(value.toString()));
                setFont(font(11, Font.BOLD));
            } else if (modelColumn == 3 || modelColumn == 4) {
                double percent = ((Number) value).doubleValue();
                double threshold = modelColumn == 3 ? 85 : 90;

                setText(percent(percent));
                setForeground(percent >= threshold ? AMBER : TEXT);
            } else if (modelColumn >= 5) {
                setText(grouped(((Number) value).longValue()));
            } else if (modelColumn == 0) {
                setFont(font(12, Font.BOLD));
            }

            return this;
        }
    }
}
