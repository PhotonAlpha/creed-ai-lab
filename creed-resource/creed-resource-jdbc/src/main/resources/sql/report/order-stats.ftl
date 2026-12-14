<#--
  GET /reports/order-stats: order count and amount per status or per customer tier. What to group by is an
  identifier, so it is chosen from this template's own list (<@column>), never passed in as text.
-->
<#assign groups = {"STATUS": "o.status", "TIER": "c.tier"}>
SELECT <@column of=groupBy from=groups/> AS group_key,
       COUNT(*) AS order_count,
       SUM(o.amount) AS amount
FROM orders o
JOIN customer c ON c.id = o.customer_id
<@where>
  <#if from??>AND o.created_at >= :from</#if>
  <#if to??>AND o.created_at < :to</#if>
  <#if excludeCancelled!false>AND o.status <> 'CANCELLED'</#if>
</@where>
GROUP BY <@column of=groupBy from=groups/>
ORDER BY group_key
