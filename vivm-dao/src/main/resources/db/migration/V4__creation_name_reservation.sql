CREATE TABLE creation_name_reservation (
    resource_type VARCHAR(16) NOT NULL,
    resource_name VARCHAR(255) NOT NULL,
    operation_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (resource_type, resource_name)
);

CREATE INDEX idx_creation_name_operation ON creation_name_reservation (operation_id);
