package com.serviqo;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

final class CustomerRepository {
    private static final String ORIGINAL_CUSTOMER = """
            id = ? AND name IS ? AND phone IS ? AND email IS ? AND address IS ? AND created_at IS ?
            """;

    record Customer(long id, String name, String phone, String email, String address, String createdAt) {
    }

    record Details(String name, String phone, String email, String address) {
    }

    enum DeleteResult {
        DELETED, HAS_VEHICLES, MISSING, CHANGED
    }

    List<Customer> search(String query, long offset) throws SQLException {
        StaffAccounts.requireManager();
        String sql = """
                SELECT id, name, phone, email, address, created_at
                FROM customers
                WHERE instr(lower(name), lower(?)) > 0 OR instr(phone, ?) > 0
                      OR CAST(id AS TEXT) = ?
                ORDER BY name COLLATE NOCASE, id
                LIMIT ? OFFSET ?
                """;
        List<Customer> customers = new ArrayList<>();
        try (Connection connection = Database.connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, query);
            statement.setString(2, query);
            statement.setString(3, query);
            Database.bindPage(statement, 4, offset);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    customers.add(new Customer(rows.getLong("id"), rows.getString("name"),
                            rows.getString("phone"), rows.getString("email"), rows.getString("address"),
                            rows.getString("created_at")));
                }
            }
        }
        return customers;
    }

    void add(Details details) throws SQLException {
        StaffAccounts.requireManager();
        String sql = "INSERT INTO customers (name, phone, email, address) VALUES (?, ?, ?, ?)";
        try (Connection connection = Database.connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(false);
            setDetails(statement, 1, details);
            StaffAccounts.commitChange(connection, statement.executeUpdate() == 1, "Added customer", null);
        }
    }

    boolean update(Customer original, Details details) throws SQLException {
        StaffAccounts.requireManager();
        String sql = "UPDATE customers SET name = ?, phone = ?, email = ?, address = ? WHERE " + ORIGINAL_CUSTOMER;
        try (Connection connection = Database.connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(false);
            setDetails(statement, 1, details);
            bindOriginal(statement, 5, original);
            return StaffAccounts.commitChange(connection, statement.executeUpdate() == 1,
                    "Updated customer details", original.id());
        }
    }

    DeleteResult delete(Customer original) throws SQLException {
        StaffAccounts.requireManager();
        String deleteSql = """
                DELETE FROM customers WHERE
                """ + ORIGINAL_CUSTOMER + """
                AND NOT EXISTS (
                    SELECT 1 FROM vehicles WHERE customer_id = customers.id
                )
                """;
        try (Connection connection = Database.connect();
             PreparedStatement delete = connection.prepareStatement(deleteSql)) {
            connection.setAutoCommit(false);
            bindOriginal(delete, 1, original);
            DeleteResult result;
            if (delete.executeUpdate() == 1) {
                StaffAccounts.recordChange(connection, "Deleted customer", original.id());
                result = DeleteResult.DELETED;
            } else {
                try (PreparedStatement check = connection.prepareStatement(
                        "SELECT (" + ORIGINAL_CUSTOMER + ") AS unchanged FROM customers WHERE id = ?")) {
                    bindOriginal(check, 1, original);
                    check.setLong(7, original.id());
                    try (ResultSet rows = check.executeQuery()) {
                        if (!rows.next()) {
                            result = DeleteResult.MISSING;
                        } else {
                            result = rows.getBoolean("unchanged") ? DeleteResult.HAS_VEHICLES : DeleteResult.CHANGED;
                        }
                    }
                }
            }
            connection.commit();
            return result;
        }
    }

    private void bindOriginal(PreparedStatement statement, int start, Customer original) throws SQLException {
        statement.setLong(start, original.id());
        setDetails(statement, start + 1, new Details(original.name(), original.phone(), original.email(), original.address()));
        statement.setString(start + 5, original.createdAt());
    }

    private void setDetails(PreparedStatement statement, int start, Details details) throws SQLException {
        statement.setString(start, details.name());
        statement.setString(start + 1, details.phone());
        statement.setString(start + 2, details.email());
        statement.setString(start + 3, details.address());
    }
}
