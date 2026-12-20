package com.taskflow.dao;

import com.taskflow.config.DatabaseConnection;
import com.taskflow.model.Priority;
import com.taskflow.model.Task;
import com.taskflow.model.TaskStatus;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Data Access Object for managing tasks in the {@code tasks} table.
 * All queries enforce administrator ownership via a JOIN on {@code projects}.
 */
public class TaskDAO {

    private static final String SELECT_BASE =
            "SELECT t.id, t.project_id, t.member_id, t.title, t.description, "
            + "t.status, t.priority, t.due_date "
            + "FROM tasks t "
            + "INNER JOIN projects p ON t.project_id = p.id ";

    /**
     * Creates a new {@code TaskDAO}.
     */
    public TaskDAO() {
    }

    /**
     * Returns all tasks belonging to projects owned by the given administrator.
     *
     * @param adminId administrator identifier
     * @return list of tasks (never {@code null})
     * @throws SQLException if a database error occurs
     */
    public List<Task> findAllByAdminId(int adminId) throws SQLException {
        String sql = SELECT_BASE
                + "WHERE p.admin_id = ? "
                + "ORDER BY t.due_date ASC, t.id ASC";

        List<Task> tasks = new ArrayList<>();
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, adminId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tasks.add(mapRow(rs));
                }
            }
        }
        return tasks;
    }

    /**
     * Returns all tasks assigned to a specific member within the administrator's scope.
     *
     * @param adminId  administrator identifier
     * @param memberId member identifier
     * @return list of tasks assigned to the member (never {@code null})
     * @throws SQLException if a database error occurs
     */
    public List<Task> findAllByMemberId(int adminId, int memberId) throws SQLException {
        String sql = SELECT_BASE
                + "WHERE p.admin_id = ? AND t.member_id = ? "
                + "ORDER BY t.due_date ASC, t.id ASC";

        List<Task> tasks = new ArrayList<>();
        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, adminId);
            ps.setInt(2, memberId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tasks.add(mapRow(rs));
                }
            }
        }
        return tasks;
    }

    /**
     * Finds a task by its identifier within the administrator's scope.
     *
     * @param adminId administrator identifier
     * @param taskId  task identifier
     * @return an {@link Optional} containing the task if found and owned by {@code adminId}
     * @throws SQLException if a database error occurs
     */
    public Optional<Task> findById(int adminId, int taskId) throws SQLException {
        String sql = SELECT_BASE + "WHERE p.admin_id = ? AND t.id = ?";

        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, adminId);
            ps.setInt(2, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Inserts a new task after verifying that the target project belongs to {@code adminId}
     * and, if {@code memberId} is non-null, that the member belongs to the same admin and
     * is assigned to that project in {@code project_members}.
     *
     * @param adminId administrator identifier
     * @param task    task to insert
     * @return generated positive task identifier
     * @throws SQLException if insertion fails or access/assignment constraints are not met
     */
    public int insert(int adminId, Task task) throws SQLException {
        validateTaskForPersistence(task);

        if (task.getMemberId() == null) {
            String sql = "INSERT INTO tasks "
                    + "(project_id, member_id, title, description, status, priority, due_date) "
                    + "SELECT p.id, ?, ?, ?, ?, ?, ? "
                    + "FROM projects p "
                    + "WHERE p.id = ? AND p.admin_id = ?";

            try (Connection conn = DatabaseConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setNull(1, Types.INTEGER);
                ps.setString(2, task.getTitle());
                ps.setString(3, safeDescription(task.getDescription()));
                ps.setString(4, task.getStatus().name());
                ps.setString(5, task.getPriority().name());
                ps.setDate(6, Date.valueOf(task.getDueDate()));
                ps.setInt(7, task.getProjectId());
                ps.setInt(8, adminId);

                return executeInsertAndGetKey(ps);
            }
        }

        String sql = "INSERT INTO tasks "
                + "(project_id, member_id, title, description, status, priority, due_date) "
                + "SELECT p.id, pm.member_id, ?, ?, ?, ?, ? "
                + "FROM projects p "
                + "INNER JOIN project_members pm ON pm.project_id = p.id "
                + "INNER JOIN members m ON m.id = pm.member_id "
                + "WHERE p.id = ? AND p.admin_id = ? AND pm.member_id = ? AND m.admin_id = ?";

        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, task.getTitle());
            ps.setString(2, safeDescription(task.getDescription()));
            ps.setString(3, task.getStatus().name());
            ps.setString(4, task.getPriority().name());
            ps.setDate(5, Date.valueOf(task.getDueDate()));
            ps.setInt(6, task.getProjectId());
            ps.setInt(7, adminId);
            ps.setInt(8, task.getMemberId());
            ps.setInt(9, adminId);

            return executeInsertAndGetKey(ps);
        }
    }

    /**
     * Updates an existing task owned by {@code adminId}, verifying that the target project
     * belongs to {@code adminId} and that any assigned member belongs to the target project.
     *
     * @param adminId administrator identifier
     * @param task    task containing updated fields and existing id
     * @return {@code true} if the task exists and is authorized; {@code false} otherwise
     * @throws SQLException if a database error occurs
     */
    public boolean update(int adminId, Task task) throws SQLException {
        validateTaskForPersistence(task);

        if (task.getMemberId() == null) {
            String updateSql = "UPDATE tasks t "
                    + "INNER JOIN projects old_p ON t.project_id = old_p.id "
                    + "INNER JOIN projects new_p ON new_p.id = ? AND new_p.admin_id = ? "
                    + "SET t.project_id = new_p.id, "
                    + "    t.member_id = ?, "
                    + "    t.title = ?, "
                    + "    t.description = ?, "
                    + "    t.status = ?, "
                    + "    t.priority = ?, "
                    + "    t.due_date = ? "
                    + "WHERE t.id = ? AND old_p.admin_id = ?";

            String existsSql = "SELECT 1 FROM tasks t "
                    + "INNER JOIN projects old_p ON t.project_id = old_p.id "
                    + "INNER JOIN projects new_p ON new_p.id = ? AND new_p.admin_id = ? "
                    + "WHERE t.id = ? AND old_p.admin_id = ?";

            try (Connection conn = DatabaseConnection.getConnection()) {
                int updatedRows;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setInt(1, task.getProjectId());
                    ps.setInt(2, adminId);
                    ps.setNull(3, Types.INTEGER);
                    ps.setString(4, task.getTitle());
                    ps.setString(5, safeDescription(task.getDescription()));
                    ps.setString(6, task.getStatus().name());
                    ps.setString(7, task.getPriority().name());
                    ps.setDate(8, Date.valueOf(task.getDueDate()));
                    ps.setInt(9, task.getId());
                    ps.setInt(10, adminId);
                    updatedRows = ps.executeUpdate();
                }
                if (updatedRows > 0) {
                    return true;
                }
                try (PreparedStatement ps = conn.prepareStatement(existsSql)) {
                    ps.setInt(1, task.getProjectId());
                    ps.setInt(2, adminId);
                    ps.setInt(3, task.getId());
                    ps.setInt(4, adminId);
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs.next();
                    }
                }
            }
        }

        String updateSql = "UPDATE tasks t "
                + "INNER JOIN projects old_p ON t.project_id = old_p.id "
                + "INNER JOIN projects new_p ON new_p.id = ? AND new_p.admin_id = ? "
                + "INNER JOIN project_members pm ON pm.project_id = new_p.id AND pm.member_id = ? "
                + "INNER JOIN members m ON m.id = pm.member_id AND m.admin_id = ? "
                + "SET t.project_id = new_p.id, "
                + "    t.member_id = pm.member_id, "
                + "    t.title = ?, "
                + "    t.description = ?, "
                + "    t.status = ?, "
                + "    t.priority = ?, "
                + "    t.due_date = ? "
                + "WHERE t.id = ? AND old_p.admin_id = ?";

        String existsSql = "SELECT 1 FROM tasks t "
                + "INNER JOIN projects old_p ON t.project_id = old_p.id "
                + "INNER JOIN projects new_p ON new_p.id = ? AND new_p.admin_id = ? "
                + "INNER JOIN project_members pm ON pm.project_id = new_p.id AND pm.member_id = ? "
                + "INNER JOIN members m ON m.id = pm.member_id AND m.admin_id = ? "
                + "WHERE t.id = ? AND old_p.admin_id = ?";

        try (Connection conn = DatabaseConnection.getConnection()) {
            int updatedRows;
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setInt(1, task.getProjectId());
                ps.setInt(2, adminId);
                ps.setInt(3, task.getMemberId());
                ps.setInt(4, adminId);
                ps.setString(5, task.getTitle());
                ps.setString(6, safeDescription(task.getDescription()));
                ps.setString(7, task.getStatus().name());
                ps.setString(8, task.getPriority().name());
                ps.setDate(9, Date.valueOf(task.getDueDate()));
                ps.setInt(10, task.getId());
                ps.setInt(11, adminId);
                updatedRows = ps.executeUpdate();
            }
            if (updatedRows > 0) {
                return true;
            }
            try (PreparedStatement ps = conn.prepareStatement(existsSql)) {
                ps.setInt(1, task.getProjectId());
                ps.setInt(2, adminId);
                ps.setInt(3, task.getMemberId());
                ps.setInt(4, adminId);
                ps.setInt(5, task.getId());
                ps.setInt(6, adminId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        }
    }

    /**
     * Deletes a task owned by {@code adminId}.
     *
     * @param adminId administrator identifier
     * @param taskId  task identifier
     * @return {@code true} if the task was deleted; {@code false} if not found or unauthorized
     * @throws SQLException if a database error occurs
     */
    public boolean delete(int adminId, int taskId) throws SQLException {
        String sql = "DELETE t FROM tasks t "
                + "INNER JOIN projects p ON t.project_id = p.id "
                + "WHERE t.id = ? AND p.admin_id = ?";

        try (Connection conn = DatabaseConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, taskId);
            ps.setInt(2, adminId);
            return ps.executeUpdate() > 0;
        }
    }

    /**
     * Updates the status of a task owned by {@code adminId}.
     *
     * @param adminId administrator identifier
     * @param taskId  task identifier
     * @param status  new task status
     * @return {@code true} if the task exists and belongs to {@code adminId}; {@code false} otherwise
     * @throws SQLException if a database error occurs
     */
    public boolean updateStatusByAdmin(int adminId, int taskId, TaskStatus status) throws SQLException {
        if (status == null) {
            throw new SQLException("Task status must not be null.");
        }

        String updateSql = "UPDATE tasks t "
                + "INNER JOIN projects p ON t.project_id = p.id "
                + "SET t.status = ? "
                + "WHERE t.id = ? AND p.admin_id = ?";

        String existsSql = "SELECT 1 FROM tasks t "
                + "INNER JOIN projects p ON t.project_id = p.id "
                + "WHERE t.id = ? AND p.admin_id = ?";

        try (Connection conn = DatabaseConnection.getConnection()) {
            int updatedRows;
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setString(1, status.name());
                ps.setInt(2, taskId);
                ps.setInt(3, adminId);
                updatedRows = ps.executeUpdate();
            }
            if (updatedRows > 0) {
                return true;
            }
            try (PreparedStatement ps = conn.prepareStatement(existsSql)) {
                ps.setInt(1, taskId);
                ps.setInt(2, adminId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        }
    }

    /**
     * Updates the status of a task assigned to {@code memberId} within {@code adminId}'s scope.
     *
     * @param adminId  administrator identifier
     * @param memberId member identifier
     * @param taskId   task identifier
     * @param status   new task status
     * @return {@code true} if the task exists, belongs to {@code adminId}, and is assigned to {@code memberId}
     * @throws SQLException if a database error occurs
     */
    public boolean updateStatusByMember(int adminId, int memberId, int taskId, TaskStatus status)
            throws SQLException {
        if (status == null) {
            throw new SQLException("Task status must not be null.");
        }

        String updateSql = "UPDATE tasks t "
                + "INNER JOIN projects p ON t.project_id = p.id "
                + "SET t.status = ? "
                + "WHERE t.id = ? AND p.admin_id = ? AND t.member_id = ?";

        String existsSql = "SELECT 1 FROM tasks t "
                + "INNER JOIN projects p ON t.project_id = p.id "
                + "WHERE t.id = ? AND p.admin_id = ? AND t.member_id = ?";

        try (Connection conn = DatabaseConnection.getConnection()) {
            int updatedRows;
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setString(1, status.name());
                ps.setInt(2, taskId);
                ps.setInt(3, adminId);
                ps.setInt(4, memberId);
                updatedRows = ps.executeUpdate();
            }
            if (updatedRows > 0) {
                return true;
            }
            try (PreparedStatement ps = conn.prepareStatement(existsSql)) {
                ps.setInt(1, taskId);
                ps.setInt(2, adminId);
                ps.setInt(3, memberId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        }
    }

    private int executeInsertAndGetKey(PreparedStatement ps) throws SQLException {
        int affectedRows = ps.executeUpdate();
        if (affectedRows == 0) {
            throw new SQLException("Task insertion failed: project or member assignment not authorized.");
        }
        try (ResultSet keys = ps.getGeneratedKeys()) {
            if (keys.next()) {
                int generatedId = keys.getInt(1);
                if (generatedId > 0) {
                    return generatedId;
                }
            }
        }
        throw new SQLException("Task insertion succeeded without returning a positive generated key.");
    }

    private Task mapRow(ResultSet rs) throws SQLException {
        int id = rs.getInt("id");
        int projectId = rs.getInt("project_id");
        Integer memberId = rs.getObject("member_id", Integer.class);
        String title = rs.getString("title");
        String description = rs.getString("description");
        TaskStatus status = TaskStatus.valueOf(rs.getString("status"));
        Priority priority = Priority.valueOf(rs.getString("priority"));
        Date sqlDate = rs.getDate("due_date");
        LocalDate dueDate = sqlDate != null ? sqlDate.toLocalDate() : null;

        return new Task(id, projectId, memberId, title, description, status, priority, dueDate);
    }

    private void validateTaskForPersistence(Task task) throws SQLException {
        if (task == null
                || task.getTitle() == null
                || task.getStatus() == null
                || task.getPriority() == null
                || task.getDueDate() == null) {
            throw new SQLException("Invalid task data: required fields must not be null.");
        }
    }

    private String safeDescription(String description) {
        return description == null ? "" : description;
    }
}
