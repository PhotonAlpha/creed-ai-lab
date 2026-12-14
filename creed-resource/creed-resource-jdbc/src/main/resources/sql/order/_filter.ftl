<#--
  Shared by order/search and order/count (included, so both always filter the same way): the FROM and the WHERE.
  Every value is a bind parameter (:name); a condition is present only when its parameter is (?? = not null).
  The service puts in only what the request had.
-->
FROM orders o
JOIN customer c ON c.id = o.customer_id
<@where>
  <#if status??>AND o.status = :status</#if>
  <#-- customerLike is already %escaped% (SqlLike): % and _ in the user's text match literally -->
  <#if customerLike??>AND LOWER(c.name) LIKE LOWER(:customerLike) ESCAPE '\'</#if>
  <#-- a collection parameter expands to :ids_1, :ids_2 ... (NamedParameterJdbcTemplate); never empty: the service
       drops an empty list, since IN () is a syntax error -->
  <#if ids??>AND o.id IN (:ids)</#if>
  <#if from??>AND o.created_at >= :from</#if>
  <#if to??>AND o.created_at < :to</#if>
  <#if minAmount??>AND o.amount >= :minAmount</#if>
</@where>
