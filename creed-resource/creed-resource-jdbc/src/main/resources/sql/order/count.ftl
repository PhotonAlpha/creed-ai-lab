<#-- GET /orders: the total for the same filter (no ORDER BY, no paging) -->
SELECT COUNT(*)
<#include "_filter.ftl">
