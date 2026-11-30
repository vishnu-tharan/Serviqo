package com.serviqo;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

final class ServiceRepository {
    private static final String JOB_QUERY = """
            SELECT j.id, j.reported_problem, j.service_description, j.service_date,
                   j.status, j.completed_at,
                   COALESCE(saved.registration_number, v.registration_number) AS registration_number,
                   COALESCE(saved.vehicle_type, v.vehicle_type) AS vehicle_type,
                   COALESCE(saved.brand, v.brand) AS brand,
                   COALESCE(saved.model, v.model) AS model,
                   COALESCE(saved.customer_name, c.name) AS owner,
                   COALESCE(saved.customer_phone, c.phone) AS owner_phone
            FROM service_jobs j
            JOIN vehicles v ON v.id = j.vehicle_id
            JOIN customers c ON c.id = v.customer_id
            LEFT JOIN completed_job_details saved ON saved.job_id = j.id
            """;

    enum Status {
        PENDING("Pending"), IN_PROGRESS("In Progress"), COMPLETED("Completed"), CANCELLED("Cancelled");

        private final String label;

        Status(String label) {
            this.label = label;
        }

        boolean isActive() {
            return this == PENDING || this == IN_PROGRESS;
        }

        List<Status> nextStatuses() {
            return switch (this) {
                case PENDING -> List.of(IN_PROGRESS, CANCELLED);
                case IN_PROGRESS -> List.of(COMPLETED, CANCELLED);
                case COMPLETED, CANCELLED -> List.of();
            };
        }

        static Status fromLabel(String label) throws SQLException {
            for (Status status : values()) {
                if (status.label.equals(label)) {
                    return status;
                }
            }
            throw new SQLException("Unknown service status: " + label);
        }

        @Override
        public String toString() {
            return label;
        }
    }

    record NewJob(long vehicleId, String problem, String description, String serviceDate) {
    }

    record Job(long id, String registration, String owner, String vehicle, String problem,
               String description, String serviceDate, Status status, String completedAt) {
    }

    record Dashboard(long customers, long vehicles, long pending, long inProgress, long completed,
                     BigDecimal completedValue, List<Job> recentJobs) {
    }

    Dashboard loadDashboard() throws SQLException {
        StaffAccounts.requireSignedIn();
        String countsSql = """
                SELECT (SELECT COUNT(*) FROM customers) AS customers,
                       (SELECT COUNT(*) FROM vehicles) AS vehicles,
                       COUNT(CASE WHEN status = 'Pending' THEN 1 END) AS pending,
                       COUNT(CASE WHEN status = 'In Progress' THEN 1 END) AS in_progress,
                       COUNT(CASE WHEN status = 'Completed' THEN 1 END) AS completed
                FROM service_jobs
                """;
        try (Connection connection = Database.connect()) {
            connection.setAutoCommit(false);
            List<Job> recentJobs = new ArrayList<>();
            String recentSql = JOB_QUERY + "ORDER BY j.service_date DESC, j.id DESC LIMIT 8";
            try (PreparedStatement statement = connection.prepareStatement(recentSql);
                 ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    recentJobs.add(readJob(rows));
                }
            }

            BigDecimal completedValue = StaffAccounts.isManager() ? loadCompletedValue(connection) : BigDecimal.ZERO;
            Dashboard dashboard;
            try (PreparedStatement statement = connection.prepareStatement(countsSql);
                 ResultSet counts = statement.executeQuery()) {
                if (!counts.next()) {
                    throw new SQLException("Workshop totals could not be loaded.");
                }
                dashboard = new Dashboard(counts.getLong("customers"), counts.getLong("vehicles"),
                        counts.getLong("pending"), counts.getLong("in_progress"), counts.getLong("completed"),
                        completedValue, List.copyOf(recentJobs));
            }
            connection.commit();
            return dashboard;
        }
    }

    private BigDecimal loadCompletedValue(Connection connection) throws SQLException {
        String sql = """
                SELECT 1 AS quantity, labor_charge_cents AS price
                FROM service_jobs WHERE status = 'Completed'
                UNION ALL
                SELECT p.quantity, p.unit_price_cents
                FROM service_parts p JOIN service_jobs j ON j.id = p.service_job_id
                WHERE j.status = 'Completed'
                """;
        BigDecimal total = BigDecimal.ZERO;
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                total = total.add(lineTotal(rows.getLong("price"), rows.getLong("quantity")));
            }
        }
        return total;
    }

    private static BigDecimal lineTotal(long priceCents, long quantity) {
        return BigDecimal.valueOf(priceCents, 2).multiply(BigDecimal.valueOf(quantity));
    }

    record Invoice(Job job, String customerPhone, Costs costs) {
        String date() {
            String completedAt = job.completedAt();
            return completedAt == null || completedAt.length() < 10
                    ? job.serviceDate() : completedAt.substring(0, 10);
        }
    }

    record PartDetails(String name, long quantity, long unitPriceCents) {
        PartDetails {
            if (name.isBlank()) {
                throw new IllegalArgumentException("Enter the part name.");
            }
            if (quantity <= 0) {
                throw new IllegalArgumentException("Enter a whole-number quantity greater than zero.");
            }
            if (unitPriceCents < 0) {
                throw new IllegalArgumentException("Enter a non-negative unit price.");
            }
        }

        BigDecimal total() {
            return lineTotal(unitPriceCents, quantity);
        }
    }

    record Part(long id, PartDetails details) {
    }

    record Costs(Status status, long laborCents, List<Part> parts) {
        Costs {
            parts = List.copyOf(parts);
        }

        BigDecimal partsTotal() {
            BigDecimal total = BigDecimal.ZERO;
            for (Part part : parts) {
                total = total.add(part.details().total());
            }
            return total;
        }

        BigDecimal grandTotal() {
            return partsTotal().add(BigDecimal.valueOf(laborCents, 2));
        }
    }

    List<Job> search(String query, String status, long offset) throws SQLException {
        StaffAccounts.requireSignedIn();
        String sql = JOB_QUERY + """
                WHERE (? IS NULL OR j.status = ?)
                  AND (instr(fold(v.registration_number), fold(?3)) > 0
                       OR instr(fold(c.name), fold(?3)) > 0
                       OR instr(fold(saved.registration_number), fold(?3)) > 0
                       OR instr(fold(saved.customer_name), fold(?3)) > 0)
                ORDER BY j.service_date DESC, j.id DESC
                LIMIT ? OFFSET ?
                """;
        List<Job> jobs = new ArrayList<>();
        try (Connection connection = Database.connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, status);
            statement.setString(2, status);
            statement.setString(3, query);
            Database.bindPage(statement, 4, offset);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    jobs.add(readJob(rows));
                }
            }
        }
        return jobs;
    }

    private static Job readJob(ResultSet rows) throws SQLException {
        String vehicle = rows.getString("brand") + " " + rows.getString("model")
                + " (" + rows.getString("vehicle_type") + ")";
        return new Job(rows.getLong("id"), rows.getString("registration_number"), rows.getString("owner"), vehicle,
                rows.getString("reported_problem"), rows.getString("service_description"), rows.getString("service_date"),
                Status.fromLabel(rows.getString("status")), rows.getString("completed_at"));
    }

    Optional<Invoice> findInvoice(long jobId) throws SQLException {
        StaffAccounts.requireManager();
        String sql = JOB_QUERY + "WHERE j.id = ? AND j.status = 'Completed'";
        try (Connection connection = Database.connect()) {
            connection.setAutoCommit(false);
            Job job = null;
            String phone = null;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setLong(1, jobId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (rows.next()) {
                        job = readJob(rows);
                        phone = rows.getString("owner_phone");
                    }
                }
            }
            Optional<Invoice> invoice = job == null ? Optional.empty()
                    : Optional.of(new Invoice(job, phone, loadCosts(connection, jobId)));
            connection.commit();
            return invoice;
        }
    }

    void add(NewJob job) throws SQLException {
        StaffAccounts.requireSignedIn();
        String sql = """
                INSERT INTO service_jobs (vehicle_id, reported_problem, service_description, service_date)
                VALUES (?, ?, ?, ?)
                """;
        try (Connection connection = Database.connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(false);
            statement.setLong(1, job.vehicleId());
            statement.setString(2, job.problem());
            statement.setString(3, job.description());
            statement.setString(4, job.serviceDate());
            StaffAccounts.commitChange(connection, statement.executeUpdate() == 1, "Created service job", null);
        }
    }

    boolean update(Job job, String description, Status newStatus) throws SQLException {
        StaffAccounts.requireSignedIn();
        if (newStatus == Status.CANCELLED || newStatus == Status.COMPLETED) {
            StaffAccounts.requireManager();
        }
        Status currentStatus = job.status();
        if (!currentStatus.isActive() || (newStatus != currentStatus && !currentStatus.nextStatuses().contains(newStatus))) {
            throw new IllegalArgumentException("This service status change is not allowed.");
        }

        String sql = """
                UPDATE service_jobs
                SET service_description = ?, status = ?,
                    completed_at = CASE WHEN ? = 'Completed' THEN CURRENT_TIMESTAMP ELSE NULL END
                WHERE id = ? AND status = ? AND service_description IS ?
                """;
        try (Connection connection = Database.connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(false);
            statement.setString(1, description);
            statement.setString(2, newStatus.toString());
            statement.setString(3, newStatus.toString());
            statement.setLong(4, job.id());
            statement.setString(5, currentStatus.toString());
            statement.setString(6, job.description());
            String action = newStatus == currentStatus ? "Updated service job repair description"
                    : "Updated service job (" + currentStatus + " to " + newStatus + ")";
            boolean changed = statement.executeUpdate() == 1;
            if (changed && newStatus == Status.COMPLETED) {
                Database.saveCompletedDetails(connection, job.id());
            }
            return StaffAccounts.commitChange(connection, changed, action, job.id());
        }
    }

    Costs loadCosts(long jobId) throws SQLException {
        StaffAccounts.requireManager();
        try (Connection connection = Database.connect()) {
            return loadCosts(connection, jobId);
        }
    }

    private Costs loadCosts(Connection connection, long jobId) throws SQLException {
        String sql = """
                SELECT j.status, j.labor_charge_cents, p.id AS part_id, p.part_name, p.quantity, p.unit_price_cents
                FROM service_jobs j
                LEFT JOIN service_parts p ON p.service_job_id = j.id
                WHERE j.id = ?
                ORDER BY p.id
                LIMIT ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, jobId);
            statement.setInt(2, Database.PARTS_PER_JOB + 1);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Service job #" + jobId + " could not be found.");
                }
                Status status = Status.fromLabel(rows.getString("status"));
                long laborCents = rows.getLong("labor_charge_cents");
                List<Part> parts = new ArrayList<>();
                do {
                    long partId = rows.getLong("part_id");
                    if (!rows.wasNull()) {
                        if (parts.size() == Database.PARTS_PER_JOB) {
                            throw new IllegalStateException("This older job exceeds the " + Database.PARTS_PER_JOB + "-part display limit.");
                        }
                        PartDetails details = new PartDetails(rows.getString("part_name"), rows.getLong("quantity"),
                                rows.getLong("unit_price_cents"));
                        parts.add(new Part(partId, details));
                    }
                } while (rows.next());
                return new Costs(status, laborCents, parts);
            }
        }
    }

    boolean addPart(long jobId, PartDetails details) throws SQLException {
        StaffAccounts.requireManager();
        String sql = """
                INSERT INTO service_parts (part_name, quantity, unit_price_cents, service_job_id)
                SELECT ?, ?, ?, id FROM service_jobs WHERE id = ? AND status IN ('Pending', 'In Progress')
                """;
        try (Connection connection = Database.connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(false);
            bindPartDetails(statement, 1, details);
            statement.setLong(4, jobId);
            return StaffAccounts.commitChange(connection, statement.executeUpdate() == 1, "Added part to service job #" + jobId, null);
        }
    }

    boolean updatePart(long jobId, Part original, PartDetails details) throws SQLException {
        StaffAccounts.requireManager();
        String sql = """
                UPDATE service_parts
                SET part_name = ?, quantity = ?, unit_price_cents = ?
                WHERE service_job_id = ? AND id = ? AND part_name = ? AND quantity = ? AND unit_price_cents = ?
                  AND EXISTS (
                      SELECT 1 FROM service_jobs
                      WHERE id = service_parts.service_job_id AND status IN ('Pending', 'In Progress')
                  )
                """;
        try (Connection connection = Database.connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(false);
            bindPartDetails(statement, 1, details);
            statement.setLong(4, jobId);
            statement.setLong(5, original.id());
            bindPartDetails(statement, 6, original.details());
            PartDetails previous = original.details();
            String action = "Updated part on job #" + jobId + " (quantity " + previous.quantity() + " to "
                    + details.quantity() + ", unit price " + previous.unitPriceCents() + " to "
                    + details.unitPriceCents() + " cents)";
            return StaffAccounts.commitChange(connection, statement.executeUpdate() == 1, action, original.id());
        }
    }

    boolean removePart(long jobId, Part original) throws SQLException {
        StaffAccounts.requireManager();
        String sql = """
                DELETE FROM service_parts
                WHERE service_job_id = ? AND id = ? AND part_name = ? AND quantity = ? AND unit_price_cents = ?
                  AND EXISTS (
                      SELECT 1 FROM service_jobs
                      WHERE id = service_parts.service_job_id AND status IN ('Pending', 'In Progress')
                  )
                """;
        try (Connection connection = Database.connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(false);
            statement.setLong(1, jobId);
            statement.setLong(2, original.id());
            bindPartDetails(statement, 3, original.details());
            return StaffAccounts.commitChange(connection, statement.executeUpdate() == 1, "Removed part from service job #" + jobId, original.id());
        }
    }

    boolean updateLabor(long jobId, long previousCents, long laborCents) throws SQLException {
        StaffAccounts.requireManager();
        if (laborCents < 0) {
            throw new IllegalArgumentException("Enter a non-negative labor charge.");
        }
        String sql = """
                UPDATE service_jobs SET labor_charge_cents = ?
                WHERE id = ? AND labor_charge_cents = ? AND status IN ('Pending', 'In Progress')
                """;
        try (Connection connection = Database.connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(false);
            statement.setLong(1, laborCents);
            statement.setLong(2, jobId);
            statement.setLong(3, previousCents);
            String action = "Updated labor charge from " + previousCents + " to " + laborCents + " cents";
            return StaffAccounts.commitChange(connection, statement.executeUpdate() == 1, action, jobId);
        }
    }

    private static void bindPartDetails(PreparedStatement statement, int firstParameter, PartDetails details) throws SQLException {
        statement.setString(firstParameter, details.name());
        statement.setLong(firstParameter + 1, details.quantity());
        statement.setLong(firstParameter + 2, details.unitPriceCents());
    }
}
