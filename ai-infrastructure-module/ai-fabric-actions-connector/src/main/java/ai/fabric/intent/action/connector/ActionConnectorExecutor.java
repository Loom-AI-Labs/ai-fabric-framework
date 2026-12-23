package ai.fabric.intent.action.connector;

import ai.fabric.dto.AIAccessSubjectContext;
import ai.fabric.http.OutboundHttpExecutionRequest;
import ai.fabric.http.OutboundHttpExecutionResponse;
import ai.fabric.http.OutboundHttpExecutor;
import ai.fabric.intent.action.ActionContext;
import ai.fabric.intent.action.ActionGroundingSufficiency;
import ai.fabric.intent.action.ActionListPayload;
import ai.fabric.intent.action.ActionObjectPayload;
import ai.fabric.intent.action.ActionPayload;
import ai.fabric.intent.action.ActionResult;
import ai.fabric.intent.action.ActionResultContracts;
import ai.fabric.intent.action.ActionTargetRef;
import ai.fabric.intent.action.ActionNativeSchemaSupport;
import ai.fabric.intent.action.ActionParameterContractValidator.ActionParameterContractException;
import ai.fabric.intent.orchestration.attachment.OrchestrationAttachment;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import ai.fabric.intent.action.ActionAccessMode;
import ai.fabric.util.UlidGenerator;

/**
 * Executes connector-backed actions by calling the Customer Connector API.
 *
 * <p>Greenfield: the connector boundary is strict and deterministic. Transport-level failures return a stable
 * error {@link ActionResult} and retries are bounded and only performed when safe.</p>
 */
@Slf4j
@Service
public class ActionConnectorExecutor {

    private static final String IDEMPOTENCY_PREFIX = "act_";

    private static final String ERROR_SERVICE_UNAVAILABLE = "SERVICE_UNAVAILABLE";
    private static final String ERROR_TIMEOUT = "TIMEOUT";
    private static final String ERROR_RATE_LIMITED = "RATE_LIMITED";
    private static final String ERROR_ACTION_EXECUTION_FAILED = "ACTION_EXECUTION_FAILED";
    private static final String ERROR_INVALID_CONFIGURATION = "INVALID_CONFIGURATION";
    private static final String ERROR_INVALID_RESPONSE = "INVALID_RESPONSE";

    private static final String HEADER_HMAC_TIMESTAMP = "X-AIFABRIC-TIMESTAMP";
    private static final String HEADER_HMAC_NONCE = "X-AIFABRIC-NONCE";
    private static final String HEADER_HMAC_SIGNATURE = "X-AIFABRIC-SIGNATURE";

    private static final Set<String> RETRYABLE_ERROR_CODES = Set.of(
        ERROR_TIMEOUT,
        ERROR_SERVICE_UNAVAILABLE,
        ERROR_RATE_LIMITED
    );
    private static final Pattern MCP_SECRET_REF = Pattern.compile("^MCP_SECRET_[A-Z0-9_]+$");

    private final AIActionConnectorProperties properties;
    private final OutboundHttpExecutor outboundHttpExecutor;
    private final ObjectMapper objectMapper;
    private final UlidGenerator ulidGenerator;
    private final Clock clock;
    private final McpActionExecutor mcpActionExecutor;

    public ActionConnectorExecutor(AIActionConnectorProperties properties,
                                   OutboundHttpExecutor outboundHttpExecutor,
                                   ObjectProvider<ObjectMapper> objectMapperProvider,
                                   Clock clock) {
        this(properties, outboundHttpExecutor, objectMapperProvider, clock, (McpActionExecutor) null);
    }

    @Autowired
    public ActionConnectorExecutor(AIActionConnectorProperties properties,
                                   OutboundHttpExecutor outboundHttpExecutor,
                                   ObjectProvider<ObjectMapper> objectMapperProvider,
                                   Clock clock,
                                   ObjectProvider<McpActionExecutor> mcpActionExecutorProvider) {
        this(
            properties,
            outboundHttpExecutor,
            objectMapperProvider,
            clock,
            mcpActionExecutorProvider != null ? mcpActionExecutorProvider.getIfAvailable() : null
        );
    }

    public ActionConnectorExecutor(AIActionConnectorProperties properties,
                                   OutboundHttpExecutor outboundHttpExecutor,
                                   ObjectProvider<ObjectMapper> objectMapperProvider,
                                   Clock clock,
                                   McpActionExecutor mcpActionExecutor) {
        this.properties = properties;
        this.outboundHttpExecutor = outboundHttpExecutor;
        this.objectMapper = objectMapperProvider != null
            ? objectMapperProvider.getIfAvailable(ObjectMapper::new)
            : new ObjectMapper();
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.ulidGenerator = new UlidGenerator(this.clock);
        this.mcpActionExecutor = mcpActionExecutor;
    }

    public boolean hasMcpActionExecutor() {
        return mcpActionExecutor != null && mcpActionExecutor.isAvailable();
    }

    /**
     * Execute an action via the connector.
     *
     * @param actionId framework action identifier
     * @param accessMode side-effect semantics (required)
     * @param params action parameters (nullable)
     * @param context action context (nullable)
     * @return action result (never null)
     */
    public ActionResult execute(String actionId,
                                ActionAccessMode accessMode,
                                Map<String, Object> params,
                                ActionContext context) {
        return execute(actionId, accessMode, params, context, null);
    }

    public ActionResult execute(String actionId,
                                ActionAccessMode accessMode,
                                Map<String, Object> params,
                                ActionContext context,
                                Map<String, Object> actionConfig) {
        if (!StringUtils.hasText(actionId)) {
            throw new IllegalArgumentException("actionId is required");
        }
        if (accessMode == null) {
            throw new IllegalArgumentException("accessMode is required");
        }

        if (actionConfig != null && actionConfig.get(ActionNativeSchemaSupport.INPUT_SCHEMA) instanceof Map<?, ?> schema) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> inputSchema = (Map<String, Object>) schema;
                ActionNativeSchemaSupport.validateInput(inputSchema, params);
            } catch (ActionParameterContractException ex) {
                return failure(ex.reason(), ex.getMessage());
            } catch (IllegalArgumentException ex) {
                return failure(ERROR_INVALID_CONFIGURATION, "Action native input schema is invalid.");
            }
        }

        var orchestration = context == null ? null : context.orchestrationContext();
        var workflow = orchestration == null ? null : orchestration.getWorkflowExecution();
        if (!accessMode.isReadOnly() && workflow != null && workflow.authority() instanceof WorkflowWriteBinding binding
            && binding.requiresWriteBinding()) {
            if (isMcpToolAction(actionConfig)) return blockedWrite();
            return boundWrite(actionId, params, workflow, orchestration.getWorkflowOperationId(), false);
        }
        boolean mcpToolAction = isMcpToolAction(actionConfig);
        boolean connectorDispatchedMcpAction;
        try {
            connectorDispatchedMcpAction = mcpToolAction && usesConnectorMcpDispatch(actionConfig);
        } catch (Exception ex) {
            String message = safeConfigErrorMessage(ex.getMessage());
            log.warn("Connector action '{}' skipped due to invalid MCP dispatch configuration: {}", actionId, message);
            return failure(ERROR_INVALID_CONFIGURATION, message);
        }
        if (mcpToolAction && !connectorDispatchedMcpAction && hasMcpActionExecutor()) {
            ActionResult mcpResult = mcpActionExecutor.execute(actionId, accessMode, params, context, actionConfig);
            if (mcpResult != null && (mcpResult.isSuccess()
                || !McpActionExecutor.ERROR_MCP_TOOL_NOT_AVAILABLE.equals(mcpResult.getErrorCode())
                || !hasConfiguredMcpGateway())) {
                return mcpResult;
            }
            log.debug("Spring AI MCP bridge could not resolve action '{}'; falling back to the configured MCP gateway.", actionId);
        }
        String url;
        try {
            url = mcpToolAction && !connectorDispatchedMcpAction
                ? buildMcpGatewayExecuteUrl()
                : buildExecuteUrl();
        } catch (Exception ex) {
            String message = safeConfigErrorMessage(ex != null ? ex.getMessage() : null);
            log.warn("Connector action '{}' skipped due to invalid {} configuration: {}",
                actionId,
                mcpToolAction && !connectorDispatchedMcpAction ? "MCP gateway" : "connector",
                message);
            return failure(ERROR_INVALID_CONFIGURATION, message);
        }
        String idempotencyKey = needsIdempotency(accessMode) ? generateIdempotencyKey() : null;

        Map<String, Object> request = new LinkedHashMap<>();
        request.put(ActionConnectorProtocol.KEY_ACTION_ID, actionId.trim());
        request.put(ActionConnectorProtocol.KEY_PARAMS, params != null ? new LinkedHashMap<>(params) : Map.of());
        if (StringUtils.hasText(idempotencyKey)) {
            request.put(ActionConnectorProtocol.KEY_IDEMPOTENCY_KEY, idempotencyKey);
        }
        request.put(ActionConnectorProtocol.KEY_TRACE, buildTrace(context, actionConfig));

        String body = writeJson(request);
        HttpHeaders headers;
        try {
            headers = mcpToolAction && !connectorDispatchedMcpAction
                ? buildMcpGatewayHeaders()
                : buildHeaders(body);
        } catch (Exception ex) {
            String message = safeConfigErrorMessage(ex != null ? ex.getMessage() : null);
            log.warn("Connector action '{}' skipped due to invalid {} configuration: {}",
                actionId,
                mcpToolAction && !connectorDispatchedMcpAction ? "MCP gateway" : "connector",
                message);
            return failure(ERROR_INVALID_CONFIGURATION, message);
        }
        Map<String, String> headerValues = new LinkedHashMap<>();
        headers.forEach((key, values) -> {
            if (StringUtils.hasText(key) && values != null && !values.isEmpty()) {
                headerValues.put(key, values.getFirst());
            }
        });

        int maxAttempts = Math.max(1, properties != null ? properties.getMaxAttempts() : 1);
        // A generated key does not prove an MCP receiver deduplicates uncertain writes.
        if (mcpToolAction && needsIdempotency(accessMode) && !hasQualifiedMcpDeduplication(actionConfig)) {
            maxAttempts = 1;
        }
        Duration backoff = properties != null && properties.getInitialBackoff() != null
            ? properties.getInitialBackoff()
            : Duration.ofSeconds(1);
        Duration connectTimeout = properties != null ? properties.getConnectTimeout() : null;
        Duration readTimeout = properties != null ? properties.getReadTimeout() : null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                OutboundHttpExecutionResponse response = outboundHttpExecutor.execute(
                    new OutboundHttpExecutionRequest(
                        url,
                        HttpMethod.POST,
                        headerValues,
                        body,
                        connectTimeout,
                        readTimeout
                    )
                );
                ActionResult result = parseResponse(response, actionId);

                if (shouldRetryResult(result, accessMode, idempotencyKey) && attempt < maxAttempts) {
                    sleep(backoffForAttempt(backoff, attempt));
                    continue;
                }

                return result != null ? result : failure(ERROR_SERVICE_UNAVAILABLE, "Connector returned null result.");
            } catch (Exception ex) {
                if (ex instanceof IllegalArgumentException) {
                    String message = safeConfigErrorMessage(ex.getMessage());
                    log.warn("Connector action '{}' skipped due to invalid connector configuration: {}", actionId, message);
                    return failure(ERROR_INVALID_CONFIGURATION, message);
                }
                if (shouldRetryException(ex, accessMode, idempotencyKey) && attempt < maxAttempts) {
                    sleep(backoffForAttempt(backoff, attempt));
                    continue;
                }
                log.warn("Connector action '{}' failed (attempt {}/{}): {}", actionId, attempt, maxAttempts, ex.getMessage());
                return failure(ERROR_SERVICE_UNAVAILABLE, "Connector service is unavailable.");
            }
        }

        return failure(ERROR_SERVICE_UNAVAILABLE, "Connector service is unavailable.");
    }

    public ActionResult lookupWrite(String actionId, String operationId,
                                    ai.fabric.intent.orchestration.workflow.WorkflowExecution workflow) {
        return boundWrite(actionId, Map.of(), workflow, operationId, true);
    }

    // The durable reservation is the only authority for a write. Never use trace fields
    // or customer parameters as a permit, and never apply transport retries here.
    private ActionResult boundWrite(String actionId, Map<String, Object> params,
                                    ai.fabric.intent.orchestration.workflow.WorkflowExecution workflow,
                                    String operation, boolean lookup) {
        String url;
        String body;
        WorkflowWriteBinding.Permit permit;
        Map<String, String> headers = new LinkedHashMap<>();
        try {
            if (workflow == null || !(workflow.authority() instanceof WorkflowWriteBinding binding)
                || !binding.requiresWriteBinding() || workflow.request().previewOnly()) return blockedWrite();
            String work = workflow.request().workId();
            workflow.checkpoints().verifyLease(work);
            binding.verify(workflow.request());
            var checkpoint = workflow.checkpoints().find(work).orElseThrow();
            var step = checkpoint.steps().getLast();
            if (!work.equals(checkpoint.workId()) || !step.write() || !step.action().equals(actionId)
                || !step.operationId().equals(operation)
                || step.effect() != ai.fabric.intent.orchestration.workflow.WorkflowCheckpoint.Effect.DISPATCHING
                    && !(lookup && step.effect() == ai.fabric.intent.orchestration.workflow.WorkflowCheckpoint.Effect.OUTCOME_UNKNOWN))
                return blockedWrite();
            url = buildExecuteUrl();
            String parameters = writeJson(params == null ? Map.of() : params);
            permit = binding.authorizeWrite(actionId, operation, url, lookup, parameters);
            if (permit == null || !StringUtils.hasText(permit.reference()) || permit.reference().length() > 8192
                || !StringUtils.hasText(permit.logicalKey()) || permit.expiresAt().isAfter(checkpoint.deadline())) return blockedWrite();
            // Preserve the exact parameter encoding for proof verification across different JSON libraries.
            body = writeJson(Map.of("idempotencyKey", permit.logicalKey(),
                "workflowInvocation", Map.of("action", actionId, "reference", permit.reference(), "parameters", parameters, "lookup", lookup)));
            buildHeaders(body).forEach((key, values) -> headers.put(key, values.getFirst()));
            workflow.checkpoints().verifyLease(work);
            binding.verify(workflow.request());
            if (!clock.instant().isBefore(permit.expiresAt())) return blockedWrite();
        } catch (RuntimeException denied) {
            return blockedWrite();
        }
        try {
            var response = outboundHttpExecutor.execute(new OutboundHttpExecutionRequest(url, HttpMethod.POST,
                headers, body, properties.getConnectTimeout(), properties.getReadTimeout()));
            if (response == null || response.statusCode() != 200) throw new WorkflowWriteBinding.Indeterminate();
            var json = objectMapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(response.body());
            var proof = json.path("workflowDisposition");
            if (!permit.logicalKey().equals(proof.path("operation").textValue()) || !json.path("success").isBoolean())
                throw new WorkflowWriteBinding.Indeterminate();
            String state = proof.path("state").textValue();
            String receipt = proof.path("receipt").textValue();
            if ("EXECUTED".equals(state) && json.path("success").booleanValue()
                && receipt != null && receipt.matches("[A-Za-z0-9._:-]{1,128}") && !permit.reference().equals(receipt))
                return ActionResult.builder().success(true).message("Operation confirmed.")
                    .data(ActionObjectPayload.of(Map.of("receipt", receipt, "operationId", operation, "status", state))).build();
            if (!lookup && !json.path("success").booleanValue() && receipt == null) {
                if ("NOT_DISPATCHED".equals(state)) return blockedWrite();
                if ("REJECTED".equals(state)) {
                    String field = proof.path("invalidField").textValue();
                    if (field != null && field.matches("[A-Za-z][A-Za-z0-9_.]{0,63}") && params != null && params.containsKey(field))
                        return ActionResult.builder().success(false).errorCode("WORKFLOW_INPUT_REJECTED")
                            .message("Receiver rejected an input without committing.")
                            .data(ActionObjectPayload.of(Map.of("invalidField", field, "committed", false))).build();
                    return failure("WORKFLOW_WRITE_REJECTED", "The receiver rejected the operation.");
                }
            }
        } catch (Exception unknown) {
            // Do not propagate connector content, exception text, or the opaque reference.
            throw new WorkflowWriteBinding.Indeterminate();
        }
        throw new WorkflowWriteBinding.Indeterminate();
    }

    private ActionResult blockedWrite() {
        return failure("WORKFLOW_WRITE_NOT_DISPATCHED", "The protected operation could not be dispatched.");
    }

    private boolean needsIdempotency(ActionAccessMode accessMode) {
        return accessMode == ActionAccessMode.WRITE_ONLY || accessMode == ActionAccessMode.READ_WRITE;
    }

    private boolean hasQualifiedMcpDeduplication(Map<String, Object> actionConfig) {
        if (!(actionConfig.get("execution") instanceof Map<?, ?> execution)
            || !(execution.get("mcp") instanceof Map<?, ?> mcp)
            || !(mcp.get("receiverDeduplication") instanceof Map<?, ?> contract)) {
            return false;
        }
        return Boolean.TRUE.equals(contract.get("qualified"))
            && contract.get("contractId") instanceof String id && StringUtils.hasText(id)
            && "CONNECTOR_REQUEST_IDEMPOTENCY_KEY".equals(contract.get("keyTransport"));
    }

    private String generateIdempotencyKey() {
        return IDEMPOTENCY_PREFIX + ulidGenerator.nextUlid();
    }

    private Map<String, Object> buildTrace(ActionContext context, Map<String, Object> actionConfig) {
        Map<String, Object> trace = new LinkedHashMap<>();
        if (actionConfig != null && !actionConfig.isEmpty()) {
            trace.put("actionConfig", new LinkedHashMap<>(actionConfig));
            Map<String, String> secretValues = resolveMcpSecretValues(actionConfig);
            if (!secretValues.isEmpty()) {
                trace.put("mcpSecretValues", secretValues);
            }
        }
        if (context == null) {
            return trace;
        }
        putIfText(trace, ActionConnectorProtocol.TRACE_REQUEST_ID, context.requestId());
        putIfText(trace, ActionConnectorProtocol.TRACE_CONVERSATION_ID, context.conversationId());
        putIfText(trace, ActionConnectorProtocol.TRACE_USER_ID, context.userId());
        putIfText(trace, ActionConnectorProtocol.TRACE_SESSION_ID, context.sessionId());
        Map<String, Object> authContext = buildAuthContextTrace(context.authContext());
        if (!authContext.isEmpty()) {
            trace.put(ActionConnectorProtocol.TRACE_AUTH_CONTEXT, authContext);
        }
        putIfText(trace, "shopDomain", resolveShopDomainTraceValue(context));
        return trace;
    }

    private Map<String, String> resolveMcpSecretValues(Map<String, Object> actionConfig) {
        Set<String> refs = collectMcpSecretRefs(actionConfig);
        if (refs.isEmpty()) {
            return Map.of();
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String ref : refs) {
            String value = firstNonBlank(System.getenv(ref), System.getProperty(ref));
            if (StringUtils.hasText(value)) {
                values.put(ref, value.trim());
            }
        }
        return values.isEmpty() ? Map.of() : Map.copyOf(values);
    }

    private Set<String> collectMcpSecretRefs(Object value) {
        Set<String> refs = new java.util.LinkedHashSet<>();
        collectMcpSecretRefs(value, refs);
        return refs;
    }

    private void collectMcpSecretRefs(Object value, Set<String> refs) {
        if (value == null) {
            return;
        }
        if (value instanceof CharSequence text) {
            String candidate = text.toString().trim();
            if (MCP_SECRET_REF.matcher(candidate).matches()) {
                refs.add(candidate);
            }
            return;
        }
        if (value instanceof Map<?, ?> map) {
            map.values().forEach(item -> collectMcpSecretRefs(item, refs));
            return;
        }
        if (value instanceof Iterable<?> iterable) {
            iterable.forEach(item -> collectMcpSecretRefs(item, refs));
        }
    }

    private String firstNonBlank(String first, String second) {
        if (StringUtils.hasText(first)) {
            return first;
        }
        return StringUtils.hasText(second) ? second : null;
    }

    private Map<String, Object> buildAuthContextTrace(AIAccessSubjectContext authContext) {
        if (authContext == null) {
            return Map.of();
        }
        Map<String, Object> trace = new LinkedHashMap<>();
        putIfText(trace, "subjectId", authContext.getSubjectId());
        putIfText(trace, "subjectType", authContext.getSubjectType());
        putIfText(trace, "authMode", authContext.getAuthMode());
        putIfText(trace, "callerType", authContext.getCallerType());
        putIfText(trace, "sessionId", authContext.getSessionId());
        putIfText(trace, "deploymentId", authContext.getDeploymentId());
        putIfText(trace, "customerId", authContext.getCustomerId());
        putIfText(trace, "tenantId", authContext.getTenantId());
        putIfText(trace, "issuer", authContext.getIssuer());
        putIfText(trace, "expiresAt", authContext.getExpiresAt());
        if (authContext.getGrantedScopes() != null && !authContext.getGrantedScopes().isEmpty()) {
            trace.put("grantedScopes", authContext.getGrantedScopes());
        }
        if (authContext.getAudiences() != null && !authContext.getAudiences().isEmpty()) {
            trace.put("audiences", authContext.getAudiences());
        }
        return trace.isEmpty() ? Map.of() : Map.copyOf(trace);
    }

    private void putIfText(Map<String, Object> out, String key, String value) {
        if (out == null || !StringUtils.hasText(key) || !StringUtils.hasText(value)) {
            return;
        }
        out.put(key, value.trim());
    }

    private String resolveShopDomainTraceValue(ActionContext context) {
        if (context == null) {
            return null;
        }
        String value = firstText(context.metadata(), "shopDomain", "shop_domain", "storeDomain", "store_domain");
        if (StringUtils.hasText(value)) {
            return value;
        }
        if (context.orchestrationContext() == null || context.orchestrationContext().getAttachments() == null) {
            return null;
        }
        for (OrchestrationAttachment attachment : context.orchestrationContext().getAttachments()) {
            if (attachment == null) {
                continue;
            }
            value = firstText(attachment.getMetadata(), "shopDomain", "shop_domain", "storeDomain", "store_domain");
            if (StringUtils.hasText(value)) {
                return value;
            }
        }
        return null;
    }

    private String firstText(Map<String, ?> source, String... keys) {
        if (source == null || source.isEmpty() || keys == null) {
            return null;
        }
        for (String key : keys) {
            if (!StringUtils.hasText(key)) {
                continue;
            }
            Object value = source.get(key);
            if (value != null && StringUtils.hasText(value.toString())) {
                return value.toString().trim();
            }
        }
        return null;
    }

    private String buildExecuteUrl() {
        String baseUrl = properties != null ? properties.getBaseUrl() : null;
        if (!StringUtils.hasText(baseUrl)) {
            throw new IllegalStateException("ai.actions.connector.baseUrl is required to execute connector actions.");
        }
        String base = baseUrl.trim();
        String baseLower = base.toLowerCase(Locale.ROOT);
        if (!(baseLower.startsWith("http://") || baseLower.startsWith("https://"))) {
            throw new IllegalStateException("ai.actions.connector.baseUrl must be an absolute URL starting with http:// or https:// (example: https://<connector>.railway.app).");
        }
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }

        String path = properties != null ? properties.getExecutePath() : null;
        if (!StringUtils.hasText(path)) {
            path = ActionConnectorProtocol.PATH_DEFAULT_EXECUTE;
        }
        String p = path.trim();
        if (!p.startsWith("/")) {
            p = "/" + p;
        }

        return base + p;
    }

    private String buildMcpGatewayExecuteUrl() {
        AIActionConnectorProperties.McpGatewayProperties gateway = properties != null ? properties.getMcpGateway() : null;
        String baseUrl = gateway != null ? gateway.getBaseUrl() : null;
        if (!StringUtils.hasText(baseUrl)) {
            throw new IllegalStateException("ai.actions.connector.mcp-gateway.base-url is required to execute mcp-tool actions.");
        }
        String base = baseUrl.trim();
        String baseLower = base.toLowerCase(Locale.ROOT);
        if (!(baseLower.startsWith("http://") || baseLower.startsWith("https://"))) {
            throw new IllegalStateException("ai.actions.connector.mcp-gateway.base-url must be an absolute URL starting with http:// or https://.");
        }
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }

        String path = gateway != null ? gateway.getExecutePath() : null;
        if (!StringUtils.hasText(path)) {
            path = "/api/internal/mcp/actions/execute";
        }
        String p = path.trim();
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        return base + p;
    }

    private String safeConfigErrorMessage(String message) {
        if (!StringUtils.hasText(message)) {
            return "Invalid connector configuration.";
        }
        String normalized = message.trim();
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.contains("uri is not absolute")) {
            return "Invalid ai.actions.connector.baseUrl: it must include http:// or https:// (example: https://<connector>.railway.app).";
        }
        return normalized;
    }

    private HttpHeaders buildHeaders(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        AIActionConnectorProperties.ApiKeyProperties apiKey = properties != null ? properties.getApiKey() : null;
        if (apiKey != null && StringUtils.hasText(apiKey.getHeader()) && StringUtils.hasText(apiKey.getValue())) {
            headers.set(apiKey.getHeader().trim(), apiKey.getValue().trim());
        }

        AIActionConnectorProperties.HmacProperties hmac = properties != null ? properties.getHmac() : null;
        if (hmac != null && StringUtils.hasText(hmac.getSecret())) {
            String timestamp = String.valueOf(Instant.now(clock).getEpochSecond());
            String nonce = ulidGenerator.nextUlid();
            String signature = sign(hmac.getSecret(), timestamp, nonce, body);
            headers.set(headerOrDefault(hmac.getTimestampHeader(), HEADER_HMAC_TIMESTAMP), timestamp);
            headers.set(headerOrDefault(hmac.getNonceHeader(), HEADER_HMAC_NONCE), nonce);
            headers.set(headerOrDefault(hmac.getSignatureHeader(), HEADER_HMAC_SIGNATURE), signature);
        }

        return headers;
    }

    private String headerOrDefault(String configured, String fallback) {
        return StringUtils.hasText(configured) ? configured.trim() : fallback;
    }

    private HttpHeaders buildMcpGatewayHeaders() {
        AIActionConnectorProperties.McpGatewayProperties gateway = properties != null ? properties.getMcpGateway() : null;
        if (gateway == null || !StringUtils.hasText(gateway.getApiKey())) {
            throw new IllegalStateException("ai.actions.connector.mcp-gateway.api-key is required to execute mcp-tool actions.");
        }
        String header = StringUtils.hasText(gateway.getApiKeyHeader())
            ? gateway.getApiKeyHeader().trim()
            : "X-MCP-GATEWAY-API-KEY";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(header, gateway.getApiKey().trim());
        return headers;
    }

    private boolean isMcpToolAction(Map<String, Object> actionConfig) {
        if (actionConfig == null || actionConfig.isEmpty()) {
            return false;
        }
        Object adapterType = actionConfig.get("adapterType");
        if (adapterType != null && "mcp-tool".equalsIgnoreCase(adapterType.toString().trim())) {
            return true;
        }
        Object executionRaw = actionConfig.get("execution");
        if (executionRaw instanceof Map<?, ?> execution) {
            Object executionAdapterType = execution.get("adapterType");
            if (executionAdapterType != null && "mcp-tool".equalsIgnoreCase(executionAdapterType.toString().trim())) {
                return true;
            }
            return execution.containsKey("mcp");
        }
        return false;
    }

    private boolean usesConnectorMcpDispatch(Map<String, Object> actionConfig) {
        if (actionConfig == null || actionConfig.isEmpty()) {
            return false;
        }
        Object executionRaw = actionConfig.get("execution");
        if (!(executionRaw instanceof Map<?, ?> execution)) {
            return false;
        }
        Object mcpRaw = execution.get("mcp");
        if (!(mcpRaw instanceof Map<?, ?> mcp)) {
            return false;
        }
        Object rawDispatchMode = mcp.get("dispatchMode");
        if (rawDispatchMode == null || !StringUtils.hasText(rawDispatchMode.toString())) {
            return false;
        }
        String dispatchMode = rawDispatchMode.toString().trim().toUpperCase(Locale.ROOT);
        if ("CONNECTOR".equals(dispatchMode)) {
            return true;
        }
        if ("DIRECT_GATEWAY".equals(dispatchMode)) {
            return false;
        }
        throw new IllegalStateException(
            "execution.mcp.dispatchMode must be CONNECTOR or DIRECT_GATEWAY."
        );
    }

    private boolean hasConfiguredMcpGateway() {
        AIActionConnectorProperties.McpGatewayProperties gateway = properties != null ? properties.getMcpGateway() : null;
        return gateway != null
            && StringUtils.hasText(gateway.getBaseUrl())
            && StringUtils.hasText(gateway.getApiKey());
    }

    private String sign(String secret, String timestamp, String nonce, String body) {
        try {
            String message = timestamp + "\n" + nonce + "\n" + (body != null ? body : "");
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sig = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(sig);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute HMAC signature: " + ex.getMessage(), ex);
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize connector request JSON: " + ex.getMessage(), ex);
        }
    }

    private ActionResult parseResponse(OutboundHttpExecutionResponse response, String actionId) {
        if (response == null) {
            return failure(ERROR_SERVICE_UNAVAILABLE, "Connector returned no response.");
        }

        String body = response.body();
        int statusCode = response.statusCode();
        if (statusCode < 200 || statusCode >= 300) {
            return failureForHttpStatus(statusCode, body, actionId);
        }

        if (!StringUtils.hasText(body)) {
            return failure(ERROR_SERVICE_UNAVAILABLE, "Connector returned an empty response.");
        }

        Map<String, Object> parsed;
        try {
            parsed = objectMapper.readValue(body, new TypeReference<Map<String, Object>>() {});
        } catch (Exception ex) {
            return failure(ERROR_SERVICE_UNAVAILABLE, "Connector returned invalid JSON.");
        }

        boolean success = readBoolean(parsed.get(ActionConnectorProtocol.KEY_SUCCESS), false);
        String message = readString(parsed.get(ActionConnectorProtocol.KEY_MESSAGE));
        String errorCode = readString(parsed.get(ActionConnectorProtocol.KEY_ERROR_CODE));
        Object dataRaw = parsed.get(ActionConnectorProtocol.KEY_DATA);
        Object pinnedRaw = parsed.get(ActionConnectorProtocol.KEY_PINNED_TARGETS);
        ActionGroundingSufficiency groundingSufficiency;
        try {
            groundingSufficiency = parseGroundingSufficiency(
                parsed.get(ActionConnectorProtocol.KEY_GROUNDING_SUFFICIENCY)
            );
        } catch (IllegalArgumentException ex) {
            return failure(ERROR_INVALID_RESPONSE, ex.getMessage());
        }

        ActionPayload payload = null;
        if (dataRaw != null) {
            if (success) {
                try {
                    payload = toActionPayload(dataRaw, actionId);
                } catch (Exception ex) {
                    return failure(ERROR_INVALID_RESPONSE, ex.getMessage());
                }
            } else {
                payload = safeActionPayload(dataRaw, actionId);
            }
        }

        List<ActionTargetRef> pinnedTargets = toPinnedTargets(pinnedRaw);

        return ActionResult.builder()
            .success(success)
            .message(StringUtils.hasText(message) ? message : (success ? null : "Connector action failed."))
            .data(payload)
            .pinnedTargets(pinnedTargets)
            .groundingSufficiency(groundingSufficiency)
            .errorCode(success ? errorCode : (StringUtils.hasText(errorCode) ? errorCode : ERROR_ACTION_EXECUTION_FAILED))
            .build();
    }

    private ActionGroundingSufficiency parseGroundingSufficiency(Object raw) {
        if (raw == null || !StringUtils.hasText(raw.toString())) {
            return null;
        }
        try {
            return ActionGroundingSufficiency.valueOf(raw.toString().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                "groundingSufficiency must be SUFFICIENT or INSUFFICIENT."
            );
        }
    }

    private ActionResult failureForHttpStatus(int statusCode, String body, String actionId) {
        if (StringUtils.hasText(body)) {
            try {
                Map<String, Object> parsed = objectMapper.readValue(body, new TypeReference<Map<String, Object>>() {});
                if (parsed != null && !readBoolean(parsed.get(ActionConnectorProtocol.KEY_SUCCESS), false)) {
                    String errorCode = readString(parsed.get(ActionConnectorProtocol.KEY_ERROR_CODE));
                    String message = readString(parsed.get(ActionConnectorProtocol.KEY_MESSAGE));
                    Object dataRaw = parsed.get(ActionConnectorProtocol.KEY_DATA);
                    Object pinnedRaw = parsed.get(ActionConnectorProtocol.KEY_PINNED_TARGETS);
                    ActionPayload payload = safeActionPayload(dataRaw, actionId);
                    return ActionResult.builder()
                        .success(false)
                        .message(StringUtils.hasText(message) ? message : "Connector returned HTTP " + statusCode + ".")
                        .data(payload)
                        .pinnedTargets(toPinnedTargets(pinnedRaw))
                        .errorCode(StringUtils.hasText(errorCode) ? errorCode : errorCodeForStatus(statusCode))
                        .build();
                }
            } catch (Exception ignored) {
                // Fall through to deterministic status mapping.
            }
        }
        return failure(errorCodeForStatus(statusCode), "Connector returned HTTP " + statusCode + ".");
    }

    private ActionPayload safeActionPayload(Object dataRaw, String actionId) {
        if (dataRaw == null) {
            return null;
        }
        try {
            return toActionPayload(dataRaw, actionId);
        } catch (Exception ex) {
            log.debug("Ignoring invalid connector failure payload for action '{}': {}", actionId, ex.getMessage());
            return null;
        }
    }

    private String errorCodeForStatus(int statusCode) {
        if (statusCode == 408) {
            return ERROR_TIMEOUT;
        }
        if (statusCode == 429) {
            return ERROR_RATE_LIMITED;
        }
        if (statusCode >= 500 || statusCode <= 0) {
            return ERROR_SERVICE_UNAVAILABLE;
        }
        return ERROR_ACTION_EXECUTION_FAILED;
    }

    private ActionPayload toActionPayload(Object raw, String actionId) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalStateException("Connector action '" + actionId + "' returned invalid data payload (expected object).");
        }

        Map<String, Object> fields = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            fields.put(entry.getKey().toString(), entry.getValue());
        }

        if (fields.containsKey(ActionResultContracts.LIST_ITEMS)) {
            return toListPayload(fields, actionId);
        }

        // Object payload: reserved list keys are forbidden.
        return ActionObjectPayload.of(fields);
    }

    @SuppressWarnings("unchecked")
    private ActionPayload toListPayload(Map<String, Object> fields, String actionId) {
        Object itemsRaw = fields.get(ActionResultContracts.LIST_ITEMS);
        Object countRaw = fields.get(ActionResultContracts.LIST_COUNT);

        if (!(itemsRaw instanceof List<?> items)) {
            throw new IllegalStateException("Connector action '" + actionId + "': _items must be an array.");
        }
        if (!(countRaw instanceof Number number)) {
            throw new IllegalStateException("Connector action '" + actionId + "': _count must be a number.");
        }
        int count = number.intValue();
        if (count != items.size()) {
            throw new IllegalStateException("Connector action '" + actionId + "': _count must equal _items.length.");
        }

        Long totalCount = null;
        Object totalRaw = fields.get(ActionResultContracts.LIST_TOTAL_COUNT);
        if (totalRaw instanceof Number n) {
            totalCount = n.longValue();
        }

        String cursor = null;
        Object cursorRaw = fields.get(ActionResultContracts.LIST_CURSOR);
        if (cursorRaw != null && StringUtils.hasText(cursorRaw.toString())) {
            cursor = cursorRaw.toString();
        }

        Map<String, Object> extra = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : fields.entrySet()) {
            String key = entry.getKey();
            if (!StringUtils.hasText(key) || ActionResultContracts.isReservedListKey(key)) {
                continue;
            }
            extra.put(key, entry.getValue());
        }

        return ActionListPayload.of(items, count, totalCount, cursor, extra);
    }

    private List<ActionTargetRef> toPinnedTargets(Object raw) {
        if (raw == null) {
            return List.of();
        }
        try {
            if (raw instanceof List<?> list) {
                List<ActionTargetRef> out = new ArrayList<>();
                for (Object item : list) {
                    if (item == null) {
                        continue;
                    }
                    ActionTargetRef ref = objectMapper.convertValue(item, ActionTargetRef.class);
                    if (ref != null) {
                        out.add(ref);
                    }
                }
                return Collections.unmodifiableList(out);
            }
        } catch (Exception ex) {
            log.debug("Failed to parse pinnedTargets: {}", ex.getMessage());
        }
        return List.of();
    }

    private boolean shouldRetryResult(ActionResult result, ActionAccessMode accessMode, String idempotencyKey) {
        if (result == null) {
            return true;
        }
        if (result.isSuccess()) {
            return false;
        }
        if (!StringUtils.hasText(result.getErrorCode())) {
            return false;
        }
        String code = result.getErrorCode().trim().toUpperCase(Locale.ROOT);
        if (!RETRYABLE_ERROR_CODES.contains(code)) {
            return false;
        }
        return accessMode == ActionAccessMode.READ || StringUtils.hasText(idempotencyKey);
    }

    private boolean shouldRetryException(Exception ex, ActionAccessMode accessMode, String idempotencyKey) {
        if (ex == null) {
            return false;
        }
        // Contract/schema violations are not transient. Do not retry them.
        if (ex instanceof IllegalArgumentException || ex instanceof IllegalStateException) {
            return false;
        }
        return accessMode == ActionAccessMode.READ || StringUtils.hasText(idempotencyKey);
    }

    private Duration backoffForAttempt(Duration initial, int attempt) {
        Duration base = initial != null ? initial : Duration.ofSeconds(1);
        long multiplier = Math.max(1, 1L << Math.min(8, Math.max(0, attempt - 1)));
        long millis = base.toMillis() * multiplier;
        return Duration.ofMillis(Math.min(millis, Duration.ofSeconds(8).toMillis()));
    }

    private void sleep(Duration d) {
        if (d == null || d.isZero() || d.isNegative()) {
            return;
        }
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private ActionResult failure(String errorCode, String message) {
        return ActionResult.builder()
            .success(false)
            .message(message)
            .errorCode(errorCode)
            .build();
    }

    private boolean readBoolean(Object raw, boolean defaultValue) {
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        String s = raw.toString();
        return StringUtils.hasText(s) ? Boolean.parseBoolean(s.trim()) : defaultValue;
    }

    private String readString(Object raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.toString();
        return StringUtils.hasText(s) ? s.trim() : null;
    }
}
