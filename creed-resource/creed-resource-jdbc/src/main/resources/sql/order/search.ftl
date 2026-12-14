<#-- GET /orders: one page of orders. The sort column cannot be a parameter: <@orderBy> maps the request's key to
     a column written here, and refuses any other key. o.id last keeps pages stable when the sort column ties. -->
SELECT o.id, o.customer_id, c.name AS customer_name, o.status, o.amount, o.created_at
<#include "_filter.ftl">
ORDER BY <@orderBy of=sort! from={"id": "o.id", "created": "o.created_at", "amount": "o.amount"} default="created" direction=direction!/>, o.id
<#include "/common/page.ftl">
