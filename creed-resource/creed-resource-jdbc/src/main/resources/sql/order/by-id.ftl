<#-- GET /orders/{id}: one order with its customer -->
SELECT o.id, o.customer_id, c.name AS customer_name, c.email AS customer_email, c.tier AS customer_tier,
       o.status, o.amount, o.created_at
FROM orders o
JOIN customer c ON c.id = o.customer_id
WHERE o.id = :id
