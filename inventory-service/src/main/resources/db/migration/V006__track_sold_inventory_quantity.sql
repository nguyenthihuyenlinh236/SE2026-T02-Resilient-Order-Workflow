ALTER TABLE inventory
    ADD COLUMN sold_quantity INTEGER NOT NULL DEFAULT 0,
    ADD CONSTRAINT inventory_sold_quantity_nonnegative CHECK (sold_quantity >= 0),
    ADD CONSTRAINT inventory_allocated_quantity_within_on_hand
        CHECK (reserved_quantity::BIGINT + sold_quantity + other_commitments <= on_hand_quantity);
