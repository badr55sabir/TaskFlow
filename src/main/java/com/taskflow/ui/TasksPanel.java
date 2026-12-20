package com.taskflow.ui;

import com.taskflow.exception.ServiceException;
import com.taskflow.model.Member;
import com.taskflow.model.Priority;
import com.taskflow.model.Project;
import com.taskflow.model.Role;
import com.taskflow.model.Session;
import com.taskflow.model.Task;
import com.taskflow.model.TaskStatus;
import com.taskflow.service.ProjectService;
import com.taskflow.service.TaskService;

import javax.swing.BorderFactory;
import javax.swing.DefaultComboBoxModel;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.AbstractTableModel;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Window;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Swing panel for task management ({@link Role#ADMIN}) and personal task status updates
 * ({@link Role#MEMBER}). All blocking service calls run asynchronously via {@link SwingWorker}.
 */
public class TasksPanel extends JPanel {

    private final Session session;
    private final TaskService taskService;
    private final ProjectService projectService;
    private final boolean isAdmin;

    private final AtomicInteger refreshGeneration = new AtomicInteger(0);

    private List<Task> allTasks = new ArrayList<>();
    private List<Project> availableProjects = new ArrayList<>();
    private Map<Integer, Project> projectById = new HashMap<>();
    private Map<Integer, Member> memberById = new HashMap<>();

    private JComboBox<Project> projectFilterCombo;
    private JComboBox<TaskStatus> statusFilterCombo;
    private JButton refreshButton;

    private TaskTableModel tableModel;
    private JTable tasksTable;

    private JComboBox<TaskStatus> statusActionCombo;
    private JButton applyStatusButton;
    private JButton addButton;
    private JButton editButton;
    private JButton deleteButton;
    private JButton exportButton;

    private boolean busy = false;
    private boolean updatingFilterCombos = false;

    /**
     * Creates the tasks panel configured for the given user session.
     *
     * @param session active authenticated session
     */
    public TasksPanel(Session session) {
        this.session = Objects.requireNonNull(session, "La session est obligatoire.");
        this.taskService = new TaskService();
        this.projectService = new ProjectService();
        this.isAdmin = session.getRole() == Role.ADMIN;

        initializeUi();
        refreshData();
    }

    /**
     * Reloads tasks, projects, and (for administrators) project members asynchronously.
     * Called automatically by {@code MainFrame} whenever this panel is displayed.
     */
    public void refreshData() {
        final int generation = refreshGeneration.incrementAndGet();
        setBusy(true);

        SwingWorker<LoadedData, Void> worker = new SwingWorker<>() {
            @Override
            protected LoadedData doInBackground() throws Exception {
                List<Task> tasks = taskService.listTasks(session);
                List<Project> projects = projectService.listProjects(session);

                Map<Integer, Project> projectsMap = new HashMap<>();
                Map<Integer, Member> membersMap = new HashMap<>();

                for (Project project : projects) {
                    projectsMap.put(project.getId(), project);
                    if (isAdmin) {
                        List<Member> members = projectService.listProjectMembers(session, project.getId());
                        for (Member member : members) {
                            membersMap.put(member.getId(), member);
                        }
                    }
                }
                return new LoadedData(tasks, projects, projectsMap, membersMap);
            }

            @Override
            protected void done() {
                if (generation != refreshGeneration.get()) {
                    return;
                }
                setBusy(false);
                try {
                    LoadedData data = get();
                    allTasks = data.tasks;
                    availableProjects = data.projects;
                    projectById = data.projectById;
                    memberById = data.memberById;

                    populateProjectFilter(availableProjects);
                    applyLocalFilters();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    showError("Chargement des tâches interrompu.", e);
                } catch (ExecutionException e) {
                    showError("Erreur lors du chargement des tâches.", e.getCause());
                }
            }
        };
        worker.execute();
    }

    private void initializeUi() {
        setLayout(new BorderLayout(10, 10));
        setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

        add(buildHeaderPanel(), BorderLayout.NORTH);
        add(buildTablePanel(), BorderLayout.CENTER);
        add(buildActionsPanel(), BorderLayout.SOUTH);
    }

    private JPanel buildHeaderPanel() {
        JPanel headerPanel = new JPanel(new BorderLayout(8, 8));

        JLabel titleLabel = new JLabel(isAdmin ? "Gestion des tâches" : "Mes tâches");
        titleLabel.setFont(titleLabel.getFont().deriveFont(Font.BOLD, 18f));
        headerPanel.add(titleLabel, BorderLayout.WEST);

        JPanel filterPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));

        filterPanel.add(new JLabel("Projet :"));
        projectFilterCombo = new JComboBox<>();
        projectFilterCombo.setRenderer(new ProjectListRenderer("Tous les projets"));
        projectFilterCombo.addActionListener(e -> {
            if (!updatingFilterCombos) {
                applyLocalFilters();
            }
        });
        filterPanel.add(projectFilterCombo);

        filterPanel.add(new JLabel("Statut :"));
        statusFilterCombo = new JComboBox<>();
        DefaultComboBoxModel<TaskStatus> statusModel = new DefaultComboBoxModel<>();
        statusModel.addElement(null);
        for (TaskStatus status : TaskStatus.values()) {
            statusModel.addElement(status);
        }
        statusFilterCombo.setModel(statusModel);
        statusFilterCombo.setRenderer(new StatusListRenderer("Tous les statuts"));
        statusFilterCombo.addActionListener(e -> {
            if (!updatingFilterCombos) {
                applyLocalFilters();
            }
        });
        filterPanel.add(statusFilterCombo);

        refreshButton = new JButton("Actualiser");
        refreshButton.addActionListener(e -> refreshData());
        filterPanel.add(refreshButton);

        headerPanel.add(filterPanel, BorderLayout.EAST);
        return headerPanel;
    }

    private JScrollPane buildTablePanel() {
        tableModel = new TaskTableModel(isAdmin);
        tasksTable = new JTable(tableModel);
        tasksTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        tasksTable.setFillsViewportHeight(true);
        tasksTable.setRowHeight(24);
        tasksTable.getTableHeader().setReorderingAllowed(false);

        tasksTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                syncSelectedTaskStatus();
                updateButtonStates();
            }
        });

        if (isAdmin) {
            tasksTable.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    if (e.getClickCount() == 2 && !busy && getSelectedTask() != null) {
                        openTaskDialog(getSelectedTask());
                    }
                }
            });
        }

        return new JScrollPane(tasksTable);
    }

    private JPanel buildActionsPanel() {
        JPanel actionsPanel = new JPanel(new BorderLayout(8, 8));

        JPanel statusPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        statusPanel.add(new JLabel("Nouveau statut :"));
        statusActionCombo = new JComboBox<>(TaskStatus.values());
        statusActionCombo.setRenderer(new StatusListRenderer(""));
        statusPanel.add(statusActionCombo);

        applyStatusButton = new JButton("Changer le statut");
        applyStatusButton.addActionListener(e -> handleChangeStatus());
        statusPanel.add(applyStatusButton);
        actionsPanel.add(statusPanel, BorderLayout.WEST);

        if (isAdmin) {
            JPanel adminButtonsPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));

            addButton = new JButton("Ajouter");
            addButton.addActionListener(e -> handleAddTask());
            adminButtonsPanel.add(addButton);

            editButton = new JButton("Modifier");
            editButton.addActionListener(e -> handleEditTask());
            adminButtonsPanel.add(editButton);

            deleteButton = new JButton("Supprimer");
            deleteButton.addActionListener(e -> handleDeleteTask());
            adminButtonsPanel.add(deleteButton);

            exportButton = new JButton("Exporter CSV");
            exportButton.addActionListener(e -> handleExportCsv());
            adminButtonsPanel.add(exportButton);

            actionsPanel.add(adminButtonsPanel, BorderLayout.EAST);
        }

        updateButtonStates();
        return actionsPanel;
    }

    private void populateProjectFilter(List<Project> projects) {
        Project previousSelection = (Project) projectFilterCombo.getSelectedItem();
        Integer previousProjectId = previousSelection == null ? null : previousSelection.getId();

        updatingFilterCombos = true;
        try {
            DefaultComboBoxModel<Project> model = new DefaultComboBoxModel<>();
            model.addElement(null);
            Project itemToReselect = null;
            for (Project project : projects) {
                model.addElement(project);
                if (previousProjectId != null && project.getId() == previousProjectId) {
                    itemToReselect = project;
                }
            }
            projectFilterCombo.setModel(model);
            projectFilterCombo.setSelectedItem(itemToReselect);
        } finally {
            updatingFilterCombos = false;
        }
    }

    private void applyLocalFilters() {
        Project selectedProject = (Project) projectFilterCombo.getSelectedItem();
        TaskStatus selectedStatus = (TaskStatus) statusFilterCombo.getSelectedItem();

        List<Task> filtered = new ArrayList<>();
        for (Task task : allTasks) {
            if (selectedProject != null && task.getProjectId() != selectedProject.getId()) {
                continue;
            }
            if (selectedStatus != null && task.getStatus() != selectedStatus) {
                continue;
            }
            filtered.add(task);
        }

        tableModel.setTasks(filtered);
        syncSelectedTaskStatus();
        updateButtonStates();
    }

    private Task getSelectedTask() {
        int viewRow = tasksTable.getSelectedRow();
        if (viewRow < 0) {
            return null;
        }
        int modelRow = tasksTable.convertRowIndexToModel(viewRow);
        return tableModel.getTaskAt(modelRow);
    }

    private void syncSelectedTaskStatus() {
        Task selected = getSelectedTask();
        if (selected != null && selected.getStatus() != null) {
            statusActionCombo.setSelectedItem(selected.getStatus());
        }
    }

    private void setBusy(boolean busy) {
        this.busy = busy;
        setCursor(Cursor.getPredefinedCursor(busy ? Cursor.WAIT_CURSOR : Cursor.DEFAULT_CURSOR));
        updateButtonStates();
    }

    private void updateButtonStates() {
        boolean hasSelection = getSelectedTask() != null;
        boolean enabled = !busy;

        if (refreshButton != null) {
            refreshButton.setEnabled(enabled);
        }
        if (projectFilterCombo != null) {
            projectFilterCombo.setEnabled(enabled);
        }
        if (statusFilterCombo != null) {
            statusFilterCombo.setEnabled(enabled);
        }
        if (statusActionCombo != null) {
            statusActionCombo.setEnabled(enabled && hasSelection);
        }
        if (applyStatusButton != null) {
            applyStatusButton.setEnabled(enabled && hasSelection);
        }
        if (isAdmin) {
            if (addButton != null) {
                addButton.setEnabled(enabled);
            }
            if (editButton != null) {
                editButton.setEnabled(enabled && hasSelection);
            }
            if (deleteButton != null) {
                deleteButton.setEnabled(enabled && hasSelection);
            }
            if (exportButton != null) {
                exportButton.setEnabled(enabled);
            }
        }
    }

    private void handleAddTask() {
        if (!isAdmin) {
            return;
        }
        if (availableProjects.isEmpty()) {
            JOptionPane.showMessageDialog(
                    this,
                    "Aucun projet disponible. Créez d'abord un projet avant d'ajouter une tâche.",
                    "Information",
                    JOptionPane.INFORMATION_MESSAGE
            );
            return;
        }
        openTaskDialog(null);
    }

    private void handleEditTask() {
        if (!isAdmin) {
            return;
        }
        Task selected = getSelectedTask();
        if (selected == null) {
            showSelectionRequired();
            return;
        }
        if (availableProjects.isEmpty()) {
            JOptionPane.showMessageDialog(
                    this,
                    "Aucun projet disponible pour modifier cette tâche.",
                    "Information",
                    JOptionPane.INFORMATION_MESSAGE
            );
            return;
        }
        openTaskDialog(selected);
    }

    private void handleDeleteTask() {
        if (!isAdmin) {
            return;
        }
        Task selected = getSelectedTask();
        if (selected == null) {
            showSelectionRequired();
            return;
        }

        int choice = JOptionPane.showConfirmDialog(
                this,
                "Voulez-vous vraiment supprimer la tâche « " + selected.getTitle() + " » ?",
                "Confirmation de suppression",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE
        );
        if (choice != JOptionPane.YES_OPTION) {
            return;
        }

        final int taskId = selected.getId();
        setBusy(true);

        SwingWorker<Void, Void> worker = new SwingWorker<>() {
            @Override
            protected Void doInBackground() throws Exception {
                taskService.deleteTask(session, taskId);
                return null;
            }

            @Override
            protected void done() {
                setBusy(false);
                try {
                    get();
                    refreshData();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    showError("Suppression interrompue.", e);
                } catch (ExecutionException e) {
                    showError("Impossible de supprimer la tâche.", e.getCause());
                }
            }
        };
        worker.execute();
    }

    private void handleChangeStatus() {
        Task selected = getSelectedTask();
        if (selected == null) {
            showSelectionRequired();
            return;
        }
        TaskStatus targetStatus = (TaskStatus) statusActionCombo.getSelectedItem();
        if (targetStatus == null) {
            return;
        }

        final int taskId = selected.getId();
        setBusy(true);

        SwingWorker<Void, Void> worker = new SwingWorker<>() {
            @Override
            protected Void doInBackground() throws Exception {
                taskService.changeStatus(session, taskId, targetStatus);
                return null;
            }

            @Override
            protected void done() {
                setBusy(false);
                try {
                    get();
                    refreshData();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    showError("Mise à jour du statut interrompue.", e);
                } catch (ExecutionException e) {
                    showError("Impossible de modifier le statut.", e.getCause());
                }
            }
        };
        worker.execute();
    }

    private void handleExportCsv() {
        if (!isAdmin) {
            return;
        }
        JFileChooser fileChooser = new JFileChooser();
        fileChooser.setDialogTitle("Exporter les tâches en CSV");
        fileChooser.setFileFilter(new FileNameExtensionFilter("Fichiers CSV (*.csv)", "csv"));
        fileChooser.setSelectedFile(new File("taches.csv"));

        int result = fileChooser.showSaveDialog(this);
        if (result != JFileChooser.APPROVE_OPTION) {
            return;
        }

        File chosenFile = fileChooser.getSelectedFile();
        if (chosenFile == null) {
            return;
        }
        if (!chosenFile.getName().toLowerCase().endsWith(".csv")) {
            chosenFile = new File(chosenFile.getParentFile(), chosenFile.getName() + ".csv");
        }
        Path destination = chosenFile.toPath();

        if (Files.exists(destination)) {
            int overwrite = JOptionPane.showConfirmDialog(
                    this,
                    "Le fichier « " + chosenFile.getName() + " » existe déjà. Voulez-vous le remplacer ?",
                    "Confirmer le remplacement",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE
            );
            if (overwrite != JOptionPane.YES_OPTION) {
                return;
            }
        }

        setBusy(true);
        SwingWorker<Void, Void> worker = new SwingWorker<>() {
            @Override
            protected Void doInBackground() throws Exception {
                taskService.exportTasks(session, destination);
                return null;
            }

            @Override
            protected void done() {
                setBusy(false);
                try {
                    get();
                    JOptionPane.showMessageDialog(
                            TasksPanel.this,
                            "Export CSV terminé avec succès :\n" + destination.toAbsolutePath(),
                            "Export CSV",
                            JOptionPane.INFORMATION_MESSAGE
                    );
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    showError("Export CSV interrompu.", e);
                } catch (ExecutionException e) {
                    showError("Erreur lors de l'export CSV.", e.getCause());
                }
            }
        };
        worker.execute();
    }

    private void openTaskDialog(Task existingTask) {
        Window owner = SwingUtilities.getWindowAncestor(this);
        TaskFormDialog dialog = new TaskFormDialog(owner, existingTask);
        dialog.setVisible(true);
    }

    private void showSelectionRequired() {
        JOptionPane.showMessageDialog(
                this,
                "Veuillez sélectionner une tâche dans la liste.",
                "Aucune sélection",
                JOptionPane.INFORMATION_MESSAGE
        );
    }

    private void showError(String fallbackMessage, Throwable cause) {
        String message = fallbackMessage;
        if (cause instanceof ServiceException && cause.getMessage() != null && !cause.getMessage().isBlank()) {
            message = cause.getMessage();
        } else if (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()) {
            message = fallbackMessage + "\n" + cause.getMessage();
        }
        JOptionPane.showMessageDialog(this, message, "Erreur", JOptionPane.ERROR_MESSAGE);
    }

    private String resolveProjectName(int projectId) {
        Project project = projectById.get(projectId);
        return project != null ? project.getName() : "Projet #" + projectId;
    }

    private String resolveMemberName(Integer memberId) {
        if (memberId == null) {
            return "Non attribuée";
        }
        Member member = memberById.get(memberId);
        return member != null ? member.getFullName() : "Membre #" + memberId;
    }

    private static String formatStatusLabel(TaskStatus status) {
        if (status == null) {
            return "";
        }
        return switch (status) {
            case TODO -> "À faire (TODO)";
            case DOING -> "En cours (DOING)";
            case DONE -> "Terminée (DONE)";
        };
    }

    private static String formatPriorityLabel(Priority priority) {
        if (priority == null) {
            return "";
        }
        return switch (priority) {
            case LOW -> "Basse (LOW)";
            case MEDIUM -> "Moyenne (MEDIUM)";
            case HIGH -> "Haute (HIGH)";
        };
    }

    private record LoadedData(
            List<Task> tasks,
            List<Project> projects,
            Map<Integer, Project> projectById,
            Map<Integer, Member> memberById
    ) {
    }

    private class TaskTableModel extends AbstractTableModel {

        private final String[] columns;
        private final boolean adminColumns;
        private List<Task> tasks = new ArrayList<>();

        TaskTableModel(boolean adminColumns) {
            this.adminColumns = adminColumns;
            this.columns = adminColumns
                    ? new String[]{"Titre", "Projet", "Membre", "Statut", "Priorité", "Échéance"}
                    : new String[]{"Titre", "Projet", "Statut", "Priorité", "Échéance"};
        }

        void setTasks(List<Task> tasks) {
            this.tasks = new ArrayList<>(tasks);
            fireTableDataChanged();
        }

        Task getTaskAt(int rowIndex) {
            if (rowIndex < 0 || rowIndex >= tasks.size()) {
                return null;
            }
            return tasks.get(rowIndex);
        }

        @Override
        public int getRowCount() {
            return tasks.size();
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
        public boolean isCellEditable(int rowIndex, int columnIndex) {
            return false;
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            Task task = tasks.get(rowIndex);
            if (adminColumns) {
                return switch (columnIndex) {
                    case 0 -> task.getTitle();
                    case 1 -> resolveProjectName(task.getProjectId());
                    case 2 -> resolveMemberName(task.getMemberId());
                    case 3 -> formatStatusLabel(task.getStatus());
                    case 4 -> formatPriorityLabel(task.getPriority());
                    case 5 -> task.getDueDate() != null ? task.getDueDate().toString() : "";
                    default -> "";
                };
            }
            return switch (columnIndex) {
                case 0 -> task.getTitle();
                case 1 -> resolveProjectName(task.getProjectId());
                case 2 -> formatStatusLabel(task.getStatus());
                case 3 -> formatPriorityLabel(task.getPriority());
                case 4 -> task.getDueDate() != null ? task.getDueDate().toString() : "";
                default -> "";
            };
        }
    }

    private static class ProjectListRenderer extends DefaultListCellRenderer {

        private final String nullLabel;

        ProjectListRenderer(String nullLabel) {
            this.nullLabel = nullLabel;
        }

        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                      boolean isSelected, boolean cellHasFocus) {
            super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            if (value instanceof Project project) {
                setText(project.getName());
            } else {
                setText(nullLabel);
            }
            return this;
        }
    }

    private static class MemberListRenderer extends DefaultListCellRenderer {

        private final String nullLabel;

        MemberListRenderer(String nullLabel) {
            this.nullLabel = nullLabel;
        }

        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                      boolean isSelected, boolean cellHasFocus) {
            super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            if (value instanceof Member member) {
                setText(member.getFullName());
            } else {
                setText(nullLabel);
            }
            return this;
        }
    }

    private static class StatusListRenderer extends DefaultListCellRenderer {

        private final String nullLabel;

        StatusListRenderer(String nullLabel) {
            this.nullLabel = nullLabel;
        }

        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                      boolean isSelected, boolean cellHasFocus) {
            super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            if (value instanceof TaskStatus status) {
                setText(formatStatusLabel(status));
            } else {
                setText(nullLabel);
            }
            return this;
        }
    }

    private static class PriorityListRenderer extends DefaultListCellRenderer {

        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                      boolean isSelected, boolean cellHasFocus) {
            super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            if (value instanceof Priority priority) {
                setText(formatPriorityLabel(priority));
            }
            return this;
        }
    }

    private class TaskFormDialog extends JDialog {

        private final Task existingTask;
        private final boolean editMode;
        private final AtomicInteger memberLoadGeneration = new AtomicInteger(0);

        private JTextField titleField;
        private JTextArea descriptionArea;
        private JComboBox<Project> projectCombo;
        private JComboBox<Member> memberCombo;
        private JComboBox<Priority> priorityCombo;
        private JComboBox<TaskStatus> statusCombo;
        private JTextField dueDateField;

        private JButton saveButton;
        private JButton cancelButton;
        private boolean dialogSaving = false;
        private boolean loadingMembers = false;
        private Integer initialMemberIdToSelect;

        TaskFormDialog(Window owner, Task existingTask) {
            super(owner, existingTask == null ? "Nouvelle tâche" : "Modifier la tâche",
                    ModalityType.APPLICATION_MODAL);
            this.existingTask = existingTask;
            this.editMode = existingTask != null;
            this.initialMemberIdToSelect = existingTask != null ? existingTask.getMemberId() : null;

            buildDialogUi();
            populateInitialValues();
            pack();
            setMinimumSize(getPreferredSize());
            setLocationRelativeTo(owner);
        }

        private void buildDialogUi() {
            JPanel content = new JPanel(new BorderLayout(10, 10));
            content.setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 14));

            JPanel formPanel = new JPanel(new GridBagLayout());
            GridBagConstraints gbc = new GridBagConstraints();
            gbc.insets = new Insets(5, 5, 5, 5);
            gbc.anchor = GridBagConstraints.WEST;
            gbc.fill = GridBagConstraints.HORIZONTAL;

            int row = 0;

            gbc.gridx = 0;
            gbc.gridy = row;
            gbc.weightx = 0;
            formPanel.add(new JLabel("Titre :"), gbc);

            gbc.gridx = 1;
            gbc.weightx = 1;
            titleField = new JTextField(28);
            formPanel.add(titleField, gbc);
            row++;

            gbc.gridx = 0;
            gbc.gridy = row;
            gbc.weightx = 0;
            gbc.anchor = GridBagConstraints.NORTHWEST;
            formPanel.add(new JLabel("Description :"), gbc);

            gbc.gridx = 1;
            gbc.weightx = 1;
            gbc.anchor = GridBagConstraints.WEST;
            descriptionArea = new JTextArea(4, 28);
            descriptionArea.setLineWrap(true);
            descriptionArea.setWrapStyleWord(true);
            formPanel.add(new JScrollPane(descriptionArea), gbc);
            row++;

            gbc.gridx = 0;
            gbc.gridy = row;
            gbc.weightx = 0;
            formPanel.add(new JLabel("Projet :"), gbc);

            gbc.gridx = 1;
            gbc.weightx = 1;
            projectCombo = new JComboBox<>();
            projectCombo.setRenderer(new ProjectListRenderer("Sélectionner un projet"));
            formPanel.add(projectCombo, gbc);
            row++;

            gbc.gridx = 0;
            gbc.gridy = row;
            gbc.weightx = 0;
            formPanel.add(new JLabel("Membre attribué :"), gbc);

            gbc.gridx = 1;
            gbc.weightx = 1;
            memberCombo = new JComboBox<>();
            memberCombo.setRenderer(new MemberListRenderer("Non attribuée"));
            formPanel.add(memberCombo, gbc);
            row++;

            gbc.gridx = 0;
            gbc.gridy = row;
            gbc.weightx = 0;
            formPanel.add(new JLabel("Priorité :"), gbc);

            gbc.gridx = 1;
            gbc.weightx = 1;
            priorityCombo = new JComboBox<>(Priority.values());
            priorityCombo.setRenderer(new PriorityListRenderer());
            formPanel.add(priorityCombo, gbc);
            row++;

            if (editMode) {
                gbc.gridx = 0;
                gbc.gridy = row;
                gbc.weightx = 0;
                formPanel.add(new JLabel("Statut :"), gbc);

                gbc.gridx = 1;
                gbc.weightx = 1;
                statusCombo = new JComboBox<>(TaskStatus.values());
                statusCombo.setRenderer(new StatusListRenderer(""));
                formPanel.add(statusCombo, gbc);
                row++;
            }

            gbc.gridx = 0;
            gbc.gridy = row;
            gbc.weightx = 0;
            formPanel.add(new JLabel("Échéance (AAAA-MM-JJ) :"), gbc);

            gbc.gridx = 1;
            gbc.weightx = 1;
            dueDateField = new JTextField(16);
            formPanel.add(dueDateField, gbc);

            content.add(formPanel, BorderLayout.CENTER);

            JPanel buttonsPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
            cancelButton = new JButton("Annuler");
            cancelButton.addActionListener(e -> dispose());
            buttonsPanel.add(cancelButton);

            saveButton = new JButton(editMode ? "Enregistrer" : "Créer");
            saveButton.addActionListener(e -> handleSave());
            buttonsPanel.add(saveButton);

            content.add(buttonsPanel, BorderLayout.SOUTH);
            setContentPane(content);
            getRootPane().setDefaultButton(saveButton);
        }

        private void populateInitialValues() {
            DefaultComboBoxModel<Project> projectModel = new DefaultComboBoxModel<>();
            Project selectedProject = null;
            for (Project project : availableProjects) {
                projectModel.addElement(project);
                if (editMode && project.getId() == existingTask.getProjectId()) {
                    selectedProject = project;
                }
            }
            projectCombo.setModel(projectModel);

            if (editMode) {
                titleField.setText(existingTask.getTitle());
                descriptionArea.setText(existingTask.getDescription() != null ? existingTask.getDescription() : "");
                priorityCombo.setSelectedItem(existingTask.getPriority());
                statusCombo.setSelectedItem(existingTask.getStatus());
                dueDateField.setText(existingTask.getDueDate() != null ? existingTask.getDueDate().toString() : "");
                if (selectedProject != null) {
                    projectCombo.setSelectedItem(selectedProject);
                } else if (projectModel.getSize() > 0) {
                    projectCombo.setSelectedIndex(0);
                }
            } else {
                priorityCombo.setSelectedItem(Priority.MEDIUM);
                dueDateField.setText(LocalDate.now().toString());
                if (projectModel.getSize() > 0) {
                    projectCombo.setSelectedIndex(0);
                }
            }

            onProjectChanged();
            projectCombo.addActionListener(e -> onProjectChanged());
        }

        private void onProjectChanged() {
            Project selectedProject = (Project) projectCombo.getSelectedItem();
            if (selectedProject == null) {
                DefaultComboBoxModel<Member> emptyModel = new DefaultComboBoxModel<>();
                emptyModel.addElement(null);
                memberCombo.setModel(emptyModel);
                return;
            }

            final int projectId = selectedProject.getId();
            final int generation = memberLoadGeneration.incrementAndGet();
            loadingMembers = true;
            updateDialogButtons();

            SwingWorker<List<Member>, Void> worker = new SwingWorker<>() {
                @Override
                protected List<Member> doInBackground() throws Exception {
                    return projectService.listProjectMembers(session, projectId);
                }

                @Override
                protected void done() {
                    if (generation != memberLoadGeneration.get()) {
                        return;
                    }
                    loadingMembers = false;
                    updateDialogButtons();
                    try {
                        List<Member> members = get();
                        DefaultComboBoxModel<Member> model = new DefaultComboBoxModel<>();
                        model.addElement(null);
                        Member memberToSelect = null;
                        for (Member member : members) {
                            model.addElement(member);
                            if (initialMemberIdToSelect != null
                                    && member.getId() == initialMemberIdToSelect) {
                                memberToSelect = member;
                            }
                        }
                        initialMemberIdToSelect = null;
                        memberCombo.setModel(model);
                        memberCombo.setSelectedItem(memberToSelect);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        showDialogError("Chargement des membres interrompu.", e);
                    } catch (ExecutionException e) {
                        DefaultComboBoxModel<Member> fallbackModel = new DefaultComboBoxModel<>();
                        fallbackModel.addElement(null);
                        memberCombo.setModel(fallbackModel);
                        showDialogError("Impossible de charger les membres du projet.", e.getCause());
                    }
                }
            };
            worker.execute();
        }

        private void handleSave() {
            Project selectedProject = (Project) projectCombo.getSelectedItem();
            if (selectedProject == null) {
                showValidationWarning("Veuillez sélectionner un projet.");
                return;
            }

            String title = titleField.getText() == null ? "" : titleField.getText().trim();
            if (title.isEmpty() || title.length() > 120) {
                showValidationWarning("Le titre doit contenir entre 1 et 120 caractères.");
                return;
            }

            Priority selectedPriority = (Priority) priorityCombo.getSelectedItem();
            if (selectedPriority == null) {
                showValidationWarning("Veuillez sélectionner une priorité.");
                return;
            }

            LocalDate dueDate;
            try {
                dueDate = LocalDate.parse(dueDateField.getText().trim());
            } catch (DateTimeParseException | NullPointerException ex) {
                showValidationWarning("Date limite invalide. Format attendu : AAAA-MM-JJ (ex. 2026-12-31).");
                return;
            }

            Member selectedMember = (Member) memberCombo.getSelectedItem();
            Integer memberId = selectedMember != null ? selectedMember.getId() : null;
            String description = descriptionArea.getText() == null ? "" : descriptionArea.getText();
            int projectId = selectedProject.getId();

            dialogSaving = true;
            updateDialogButtons();

            SwingWorker<Void, Void> worker = new SwingWorker<>() {
                @Override
                protected Void doInBackground() throws Exception {
                    if (editMode) {
                        TaskStatus status = (TaskStatus) statusCombo.getSelectedItem();
                        Task updated = new Task(
                                existingTask.getId(),
                                projectId,
                                memberId,
                                title,
                                description,
                                status,
                                selectedPriority,
                                dueDate
                        );
                        taskService.updateTask(session, updated);
                    } else {
                        taskService.createTask(
                                session,
                                projectId,
                                memberId,
                                title,
                                description,
                                selectedPriority,
                                dueDate
                        );
                    }
                    return null;
                }

                @Override
                protected void done() {
                    dialogSaving = false;
                    updateDialogButtons();
                    try {
                        get();
                        dispose();
                        refreshData();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        showDialogError("Enregistrement interrompu.", e);
                    } catch (ExecutionException e) {
                        showDialogError("Impossible d'enregistrer la tâche.", e.getCause());
                    }
                }
            };
            worker.execute();
        }

        private void updateDialogButtons() {
            boolean enabled = !dialogSaving && !loadingMembers;
            saveButton.setEnabled(enabled);
            memberCombo.setEnabled(!loadingMembers && !dialogSaving);
            cancelButton.setEnabled(!dialogSaving);
        }

        private void showValidationWarning(String message) {
            JOptionPane.showMessageDialog(this, message, "Validation", JOptionPane.WARNING_MESSAGE);
        }

        private void showDialogError(String fallbackMessage, Throwable cause) {
            String message = fallbackMessage;
            if (cause instanceof ServiceException && cause.getMessage() != null && !cause.getMessage().isBlank()) {
                message = cause.getMessage();
            } else if (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()) {
                message = fallbackMessage + "\n" + cause.getMessage();
            }
            JOptionPane.showMessageDialog(this, message, "Erreur", JOptionPane.ERROR_MESSAGE);
        }
    }
}
