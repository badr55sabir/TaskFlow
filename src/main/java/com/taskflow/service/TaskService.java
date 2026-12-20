package com.taskflow.service;

import com.taskflow.dao.MemberDAO;
import com.taskflow.dao.ProjectDAO;
import com.taskflow.dao.TaskDAO;
import com.taskflow.exception.ServiceException;
import com.taskflow.model.Priority;
import com.taskflow.model.Role;
import com.taskflow.model.Session;
import com.taskflow.model.Task;
import com.taskflow.model.TaskStatus;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;

/**
 * Service layer for task management, validation, role-based access control,
 * and CSV export.
 */
public class TaskService {

    private static final int MAX_TITLE_LENGTH = 120;
    private static final String CSV_HEADER =
            "id,project_id,member_id,title,description,status,priority,due_date";

    private final TaskDAO taskDAO;
    private final ProjectDAO projectDAO;
    private final MemberDAO memberDAO;

    /**
     * Creates a new {@code TaskService} with its internal DAOs.
     */
    public TaskService() {
        this.taskDAO = new TaskDAO();
        this.projectDAO = new ProjectDAO();
        this.memberDAO = new MemberDAO();
    }

    /**
     * Lists all tasks visible to the authenticated user.
     * Administrators receive all tasks in their projects; members receive only
     * tasks assigned to them.
     *
     * @param session active user session
     * @return list of authorized tasks (never {@code null})
     * @throws ServiceException if the session is invalid or a database error occurs
     */
    public List<Task> listTasks(Session session) throws ServiceException {
        validateSession(session);
        try {
            if (session.getRole() == Role.ADMIN) {
                return taskDAO.findAllByAdminId(session.getAdminId());
            }
            return taskDAO.findAllByMemberId(session.getAdminId(), session.getUserId());
        } catch (SQLException e) {
            throw new ServiceException("Impossible de charger la liste des tâches.", e);
        }
    }

    /**
     * Lists all tasks assigned to a given member managed by the current administrator.
     *
     * @param session  active administrator session
     * @param memberId target member identifier
     * @return list of tasks assigned to the member (never {@code null})
     * @throws ServiceException if access is denied, the member does not exist, or a database error occurs
     */
    public List<Task> listTasksForMember(Session session, int memberId) throws ServiceException {
        requireAdmin(session);
        if (memberId <= 0) {
            throw new ServiceException("Identifiant de membre invalide.");
        }
        try {
            if (memberDAO.findById(session.getAdminId(), memberId).isEmpty()) {
                throw new ServiceException("Membre introuvable ou accès refusé.");
            }
            return taskDAO.findAllByMemberId(session.getAdminId(), memberId);
        } catch (SQLException e) {
            throw new ServiceException("Impossible de charger les tâches du membre.", e);
        }
    }

    /**
     * Creates a new task in a project owned by the administrator with initial status {@link TaskStatus#TODO}.
     *
     * @param session     active administrator session
     * @param projectId   target project identifier
     * @param memberId    optional assignee member identifier ({@code null} for unassigned)
     * @param title       task title (1 to 120 characters after trim)
     * @param description task description ({@code null} converted to empty string)
     * @param priority    task priority
     * @param dueDate     task due date
     * @return generated task identifier
     * @throws ServiceException if validation fails, access is denied, or a database error occurs
     */
    public int createTask(Session session, int projectId, Integer memberId, String title,
                          String description, Priority priority, LocalDate dueDate)
            throws ServiceException {
        requireAdmin(session);
        if (projectId <= 0) {
            throw new ServiceException("Identifiant de projet invalide.");
        }
        if (memberId != null && memberId <= 0) {
            throw new ServiceException("Identifiant de membre invalide.");
        }

        String normalizedTitle = validateAndNormalizeTitle(title);
        String normalizedDescription = normalizeDescription(description);
        validatePriority(priority);
        validateDueDate(dueDate);

        int adminId = session.getAdminId();
        try {
            verifyProjectOwnership(adminId, projectId, "Projet introuvable ou accès refusé.");
            verifyMemberAssignment(adminId, projectId, memberId);

            Task task = new Task(
                    0,
                    projectId,
                    memberId,
                    normalizedTitle,
                    normalizedDescription,
                    TaskStatus.TODO,
                    priority,
                    dueDate
            );
            return taskDAO.insert(adminId, task);
        } catch (SQLException e) {
            throw new ServiceException("Impossible de créer la tâche.", e);
        }
    }

    /**
     * Updates an existing task owned by the administrator.
     *
     * @param session active administrator session
     * @param task    task with existing identifier and updated field values
     * @throws ServiceException if validation fails, target is missing/unauthorized, or a database error occurs
     */
    public void updateTask(Session session, Task task) throws ServiceException {
        requireAdmin(session);
        if (task == null) {
            throw new ServiceException("Les données de la tâche sont obligatoires.");
        }
        if (task.getId() <= 0) {
            throw new ServiceException("Identifiant de tâche invalide.");
        }
        if (task.getProjectId() <= 0) {
            throw new ServiceException("Identifiant de projet invalide.");
        }
        if (task.getMemberId() != null && task.getMemberId() <= 0) {
            throw new ServiceException("Identifiant de membre invalide.");
        }

        String normalizedTitle = validateAndNormalizeTitle(task.getTitle());
        String normalizedDescription = normalizeDescription(task.getDescription());
        validateStatus(task.getStatus());
        validatePriority(task.getPriority());
        validateDueDate(task.getDueDate());

        int adminId = session.getAdminId();
        try {
            Task existingTask = taskDAO.findById(adminId, task.getId())
                    .orElseThrow(() -> new ServiceException("Tâche introuvable ou accès refusé."));

            if (existingTask.getProjectId() != task.getProjectId()) {
                verifyProjectOwnership(adminId, existingTask.getProjectId(),
                        "Projet d'origine introuvable ou accès refusé.");
            }
            verifyProjectOwnership(adminId, task.getProjectId(),
                    "Projet cible introuvable ou accès refusé.");
            verifyMemberAssignment(adminId, task.getProjectId(), task.getMemberId());

            Task normalizedTask = new Task(
                    task.getId(),
                    task.getProjectId(),
                    task.getMemberId(),
                    normalizedTitle,
                    normalizedDescription,
                    task.getStatus(),
                    task.getPriority(),
                    task.getDueDate()
            );

            boolean updated = taskDAO.update(adminId, normalizedTask);
            if (!updated) {
                throw new ServiceException("Tâche introuvable ou modification refusée.");
            }
        } catch (SQLException e) {
            throw new ServiceException("Impossible de mettre à jour la tâche.", e);
        }
    }

    /**
     * Deletes a task owned by the administrator.
     *
     * @param session active administrator session
     * @param taskId  task identifier
     * @throws ServiceException if access is denied, task does not exist, or a database error occurs
     */
    public void deleteTask(Session session, int taskId) throws ServiceException {
        requireAdmin(session);
        if (taskId <= 0) {
            throw new ServiceException("Identifiant de tâche invalide.");
        }
        try {
            boolean deleted = taskDAO.delete(session.getAdminId(), taskId);
            if (!deleted) {
                throw new ServiceException("Tâche introuvable ou suppression refusée.");
            }
        } catch (SQLException e) {
            throw new ServiceException("Impossible de supprimer la tâche.", e);
        }
    }

    /**
     * Changes the status of a task.
     * Administrators can update any task in their projects; members can only update
     * tasks assigned to them.
     *
     * @param session active user session
     * @param taskId  task identifier
     * @param status  new status
     * @throws ServiceException if validation fails, task is unauthorized, or a database error occurs
     */
    public void changeStatus(Session session, int taskId, TaskStatus status) throws ServiceException {
        validateSession(session);
        if (taskId <= 0) {
            throw new ServiceException("Identifiant de tâche invalide.");
        }
        validateStatus(status);

        try {
            boolean updated;
            if (session.getRole() == Role.ADMIN) {
                updated = taskDAO.updateStatusByAdmin(session.getAdminId(), taskId, status);
            } else {
                updated = taskDAO.updateStatusByMember(
                        session.getAdminId(),
                        session.getUserId(),
                        taskId,
                        status
                );
            }
            if (!updated) {
                throw new ServiceException("Tâche introuvable ou modification du statut refusée.");
            }
        } catch (SQLException e) {
            throw new ServiceException("Impossible de modifier le statut de la tâche.", e);
        }
    }

    /**
     * Exports all tasks belonging to the administrator's projects into a UTF-8 CSV file (RFC 4180).
     *
     * @param session     active administrator session
     * @param destination target CSV file path
     * @throws ServiceException if access is denied, an I/O error occurs, or a database error occurs
     */
    public void exportTasks(Session session, Path destination) throws ServiceException {
        requireAdmin(session);
        if (destination == null) {
            throw new ServiceException("Le chemin du fichier d'export est obligatoire.");
        }

        List<Task> tasks = listTasks(session);
        try (BufferedWriter writer = Files.newBufferedWriter(destination, StandardCharsets.UTF_8)) {
            writer.write(CSV_HEADER);
            writer.newLine();
            for (Task task : tasks) {
                writer.write(formatCsvRow(task));
                writer.newLine();
            }
        } catch (IOException e) {
            throw new ServiceException("Impossible d'exporter les tâches vers le fichier CSV.", e);
        }
    }

    private void validateSession(Session session) throws ServiceException {
        if (session == null || session.getRole() == null
                || session.getAdminId() <= 0 || session.getUserId() <= 0) {
            throw new ServiceException("Session utilisateur invalide.");
        }
    }

    private void requireAdmin(Session session) throws ServiceException {
        validateSession(session);
        if (session.getRole() != Role.ADMIN) {
            throw new ServiceException("Cette action est réservée à l'administrateur.");
        }
    }

    private String validateAndNormalizeTitle(String title) throws ServiceException {
        if (title == null) {
            throw new ServiceException("Le titre de la tâche est obligatoire.");
        }
        String trimmed = title.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_TITLE_LENGTH) {
            throw new ServiceException(
                    "Le titre de la tâche doit contenir entre 1 et " + MAX_TITLE_LENGTH + " caractères."
            );
        }
        return trimmed;
    }

    private String normalizeDescription(String description) {
        return description == null ? "" : description;
    }

    private void validateStatus(TaskStatus status) throws ServiceException {
        if (status == null) {
            throw new ServiceException("Le statut de la tâche est obligatoire.");
        }
    }

    private void validatePriority(Priority priority) throws ServiceException {
        if (priority == null) {
            throw new ServiceException("La priorité de la tâche est obligatoire.");
        }
    }

    private void validateDueDate(LocalDate dueDate) throws ServiceException {
        if (dueDate == null) {
            throw new ServiceException("La date limite est obligatoire.");
        }
    }

    private void verifyProjectOwnership(int adminId, int projectId, String errorMessage)
            throws SQLException, ServiceException {
        if (projectDAO.findById(adminId, projectId).isEmpty()) {
            throw new ServiceException(errorMessage);
        }
    }

    private void verifyMemberAssignment(int adminId, int projectId, Integer memberId)
            throws SQLException, ServiceException {
        if (memberId != null && !projectDAO.isMemberAssigned(adminId, projectId, memberId)) {
            throw new ServiceException("Le membre sélectionné n'est pas affecté à ce projet.");
        }
    }

    private String formatCsvRow(Task task) {
        String memberValue = task.getMemberId() == null ? "" : String.valueOf(task.getMemberId());
        String dueDateValue = task.getDueDate() == null ? "" : task.getDueDate().toString();
        return String.join(",",
                String.valueOf(task.getId()),
                String.valueOf(task.getProjectId()),
                memberValue,
                escapeCsv(task.getTitle()),
                escapeCsv(task.getDescription()),
                task.getStatus().name(),
                task.getPriority().name(),
                dueDateValue
        );
    }

    private String escapeCsv(String value) {
        if (value == null) {
            return "";
        }
        boolean needsQuotes = value.indexOf(',') >= 0
                || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0;
        if (!needsQuotes) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
}
