# 멀티테넌트 POC 설계 문서

## 개요

본 문서는 유무선 통신 빌링 시스템의 DB 스키마 분리 기반 멀티테넌시 환경에서 테넌트 간 데이터 복제, 삭제, 크로스테넌트 트랜잭션 처리, 공통 스키마 변경 처리를 위한 설계를 정의한다.

레거시 시스템에서는 모든 테넌트 데이터가 단일 테이블에 존재하여 한 트랜잭션으로 처리가 가능했으나, 신규 시스템에서는 테넌트별 스키마가 분리되어 있어 크로스테넌트 트랜잭션 관리가 핵심 과제이다.

두 가지 구현 옵션을 모두 지원한다:
- **옵션 1 (데이터 복제 방식)**: 업무처리동의 시 원본 테넌트 데이터를 대상 테넌트 스키마로 복제
- **옵션 2 (REST API 호출 방식)**: 데이터 복제 없이 원본 테넌트에 REST API로 접근

### 설계 원칙

1. **설정 기반 확장성**: 복제 대상 테이블은 프로그램 변경 없이 설정만으로 관리
2. **데이터 정합성**: 참조 무결성과 트랜잭션 일관성 보장
3. **장애 복원력**: SAGA 패턴 기반 보상 트랜잭션으로 부분 실패 대응
4. **모듈 독립성**: 기존 modular monolithic 아키텍처의 컴포넌트 구조 준수

## 아키텍처

### 전체 시스템 구조

```mermaid
graph TB
    subgraph "Modular Monolithic Application"
        subgraph "멀티테넌트 컴포넌트"
            RE[Replication Engine]
            RC[Replication Config]
            CTC[Cross Tenant Coordinator]
            CSP[Common Schema Processor]
            SM[SAGA Manager]
        end

        subgraph "기존 도메인 컴포넌트"
            ORDER[Order 컴포넌트]
            PARTY[Party 컴포넌트]
            BILLING[Billing 컴포넌트]
            OTHER[기타 컴포넌트...]
        end
    end

    subgraph "데이터 계층"
        TA[(tenantA 스키마<br/>+ 공통 스키마 접근 가능)]
        TB[(tenantB 스키마<br/>+ 공통 스키마 접근 가능)]
        META[(메타 스키마)]
    end

    RE --> TA
    RE --> TB
    RE --> RC
    CTC --> TA
    CTC --> TB
    CTC --> SM
    CSP --> TA
    CSP --> TB
    CSP --> SM
    RC --> META
```

### 컴포넌트 배치

멀티테넌트 POC는 기존 64개 컴포넌트 구조에 새로운 컴포넌트로 추가된다. 기존 아키텍처 규칙에 따라 3개의 jar로 구성한다:

1. **multi-tenant-api.jar**: 타 컴포넌트에 제공할 인터페이스 (ReplicationService, CrossTenantService 등)
2. **multi-tenant-core.jar**: 인터페이스 구현체 (ReplicationEngine, CrossTenantCoordinator 등)
3. **multi-tenant-internal.jar**: 내부 전용 기능 (SAGA Manager, Config Loader 등)

### 데이터 소스 라우팅

```mermaid
sequenceDiagram
    participant Client
    participant Router as TenantDataSourceRouter
    participant DSA as DataSource(tenantA)
    participant DSB as DataSource(tenantB)

    Client->>Router: 크로스테넌트 요청
    Router->>DSA: 원본 테넌트 연결 (공통 스키마 접근 가능)
    Router->>DSB: 대상 테넌트 연결 (공통 스키마 접근 가능)
```

테넌트별 DB 접속 계정이 다르므로, `AbstractRoutingDataSource`를 확장하여 테넌트 ID 기반으로 DataSource를 동적 라우팅한다. 크로스테넌트 작업 시 복수의 DataSource를 동시에 사용하며, 각 DataSource에 대해 독립적인 `SqlSessionFactory`와 트랜잭션 매니저를 구성한다.

**공통 스키마 접근**: 공통 스키마는 모든 테넌트 connection에서 접근 가능하다. 즉, tenantA용 connection으로 공통 스키마의 테이블(빌링 데이터 등)에도 접근할 수 있으므로, 공통 스키마 전용 DataSource를 별도로 구성하지 않는다. 공통 스키마 변경 시에는 요청의 sourceTenant 또는 targetTenant connection을 사용한다.


## 컴포넌트 및 인터페이스

### 1. Replication Engine

데이터 복제/삭제의 핵심 엔진. Replication Config에서 복제 규칙을 읽어 테넌트 간 데이터를 복제하거나 삭제한다.

```java
/**
 * 타 컴포넌트에 제공하는 복제 서비스 인터페이스 (multi-tenant-api.jar)
 */
public interface ReplicationService {

    /**
     * 업무처리동의 시 원본 테넌트 데이터를 대상 테넌트로 복제
     * @return 복제 결과 (성공/실패, 복제 건수, 대상 테이블 목록)
     */
    ReplicationResult replicate(ReplicationRequest request);

    /**
     * 업무처리동의 철회 시 대상 테넌트의 복제 데이터 삭제
     * @return 삭제 결과 (성공/실패, 삭제 건수, 대상 테이블 목록)
     */
    ReplicationResult deleteReplicated(ReplicationDeleteRequest request);
}
```

#### 복제 흐름 (옵션 1: 데이터 복제 방식)

```mermaid
sequenceDiagram
    participant Caller
    participant RE as ReplicationEngine
    participant RC as ReplicationConfig
    participant SRC as 원본 테넌트 DB
    participant TGT as 대상 테넌트 DB

    Caller->>RE: replicate(request)
    RE->>RC: getReplicationRules(contractId)
    RC-->>RE: 테이블 목록 + 순서 + 필터조건
    loop 테이블 순서대로
        RE->>SRC: SELECT (필터 조건 적용)
        SRC-->>RE: 원본 데이터
        RE->>TGT: INSERT (복제 데이터)
    end
    RE->>RE: 복제 결과 로깅
    RE-->>Caller: ReplicationResult
```

#### 삭제 흐름

삭제는 복제의 역순으로 수행하여 참조 무결성을 유지한다. 삭제 전 활성 업무 참조 검증을 수행하며, 참조 중인 업무가 있으면 삭제를 거부한다.

```mermaid
sequenceDiagram
    participant Caller
    participant RE as ReplicationEngine
    participant RC as ReplicationConfig
    participant TGT as 대상 테넌트 DB

    Caller->>RE: deleteReplicated(request)
    RE->>TGT: 활성 업무 참조 검증
    alt 참조 중인 업무 존재
        RE-->>Caller: 삭제 거부 + 참조 업무 목록
    else 참조 없음
        RE->>RC: getReplicationRules(contractId)
        RC-->>RE: 테이블 목록 (역순)
        loop 테이블 역순으로
            RE->>TGT: DELETE (복제 데이터)
        end
        RE->>RE: 삭제 결과 로깅
        RE-->>Caller: ReplicationResult
    end
```

### 2. Replication Config

복제 대상 테이블 목록과 복제 규칙을 외부 설정으로 관리하는 컴포넌트. DB 테이블 기반으로 관리하며, 애플리케이션 재배포 없이 변경 가능하다.

```java
/**
 * 복제 설정 관리 인터페이스 (multi-tenant-api.jar)
 */
public interface ReplicationConfigService {

    /** 계약 ID 기반 복제 규칙 조회 */
    List<ReplicationRule> getReplicationRules(String contractId);

    /** 복제 규칙 추가/수정 */
    void saveReplicationRule(ReplicationRule rule);

    /** 설정 유효성 검증 */
    ValidationResult validateConfig(ReplicationRule rule);

    /** 설정 변경 이력 조회 */
    List<ConfigChangeHistory> getChangeHistory(String tableName);
}
```

설정은 메타 스키마의 DB 테이블에 저장하며, 변경 시 캐시를 갱신한다. 유효하지 않은 설정(존재하지 않는 테이블명, 순환 참조 등)은 저장을 거부한다.

### 3. Cross Tenant Coordinator

크로스테넌트 트랜잭션을 조율하는 컴포넌트. 두 가지 옵션을 모두 지원한다.

```java
/**
 * 크로스테넌트 트랜잭션 조율 인터페이스 (multi-tenant-api.jar)
 */
public interface CrossTenantService {

    /** 크로스테넌트 데이터 조회 (옵션 1: 복제 데이터 기반) */
    CrossTenantQueryResult queryReplicated(CrossTenantQueryRequest request);

    /** 크로스테넌트 데이터 조회 (옵션 2: REST API 기반) */
    CrossTenantQueryResult queryViaApi(CrossTenantQueryRequest request);

    /** 크로스테넌트 변경 실행 (SAGA 패턴) */
    SagaResult executeTransaction(CrossTenantTransactionRequest request);

    /** 트랜잭션 상태 조회 */
    TransactionStatus getTransactionStatus(String transactionId);

    /** 트랜잭션 이력 조회 */
    List<TransactionHistory> getTransactionHistory(TransactionHistoryQuery query);
}
```

#### 옵션 1: 데이터 복제 방식의 크로스테넌트 트랜잭션

```mermaid
sequenceDiagram
    participant Client
    participant CTC as CrossTenantCoordinator
    participant SAGA as SagaManager
    participant DSA as 원본 테넌트 DB
    participant DSB as 대상 테넌트 DB

    Client->>CTC: executeTransaction(request)
    CTC->>SAGA: startSaga(sagaDefinition)
    SAGA->>DSB: Step 1: 대상 테넌트 변경
    SAGA->>DSA: Step 2: 원본 테넌트 변경
    alt 모든 Step 성공
        SAGA-->>CTC: SagaResult(SUCCESS)
    else Step 실패
        SAGA->>DSA: 보상: 원본 테넌트 롤백
        SAGA->>DSB: 보상: 대상 테넌트 롤백
        SAGA-->>CTC: SagaResult(COMPENSATED)
    end
    CTC->>CTC: 트랜잭션 결과 로깅
    CTC-->>Client: SagaResult
```

#### 옵션 2: REST API 호출 방식의 크로스테넌트 트랜잭션

```mermaid
sequenceDiagram
    participant Client
    participant CTC as CrossTenantCoordinator
    participant SAGA as SagaManager
    participant DSB as 대상 테넌트 DB
    participant API as 원본 테넌트 REST API

    Client->>CTC: executeTransaction(request)
    CTC->>SAGA: startSaga(sagaDefinition)
    SAGA->>DSB: Step 1: 대상 테넌트 로컬 변경
    SAGA->>API: Step 2: 원본 테넌트 REST API 호출
    alt API 호출 실패
        loop 최대 3회 재시도
            SAGA->>API: 재시도
        end
    end
    alt 모든 Step 성공
        SAGA-->>CTC: SagaResult(SUCCESS)
    else 재시도 후에도 실패
        SAGA->>DSB: 보상: 대상 테넌트 롤백
        alt 보상 성공
            SAGA-->>CTC: SagaResult(COMPENSATED)
        else 보상 실패 (3회 연속)
            SAGA-->>CTC: SagaResult(MANUAL_RECOVERY_REQUIRED)
            CTC->>CTC: 운영자 알림 발송
        end
    end
    CTC-->>Client: SagaResult
```

### 4. Common Schema Processor

공통 스키마(빌링 데이터 등)에 대한 변경 처리를 수행하는 컴포넌트.

```java
/**
 * 공통 스키마 변경 처리 인터페이스 (multi-tenant-api.jar)
 */
public interface CommonSchemaService {

    /** 공통 스키마 단일 트랜잭션 변경 (수납 처리 등) */
    CommonSchemaResult processSingleTransaction(CommonSchemaRequest request);

    /** 공통 스키마 + 테넌트 스키마 동시 변경 (SAGA 패턴) */
    SagaResult processWithTenantChanges(CommonSchemaSagaRequest request);
}
```

#### 옵션 1: 데이터 복제 방식의 공통 스키마 변경

```mermaid
sequenceDiagram
    participant Client
    participant CSP as CommonSchemaProcessor
    participant SAGA as SagaManager
    participant DSA as 원본 테넌트 DB<br/>(공통 스키마 접근 가능)
    participant DSB as 대상 테넌트 DB<br/>(공통 스키마 접근 가능)

    Client->>CSP: processWithTenantChanges(request)
    CSP->>DSA: 원본 테넌트 데이터 조회
    CSP->>DSB: 대상 테넌트 복제 데이터 조회
    CSP->>SAGA: startSaga(sagaDefinition)
    SAGA->>DSA: Step 1: 공통 스키마 변경 (원본 테넌트 connection 사용)
    SAGA->>DSA: Step 2: 원본 테넌트 스키마 변경 (필요 시)
    alt 실패
        SAGA->>DSA: 보상: 원본 테넌트 롤백
        SAGA->>DSA: 보상: 공통 스키마 롤백
    end
    CSP-->>Client: SagaResult
```

#### 옵션 2: REST API 호출 방식의 공통 스키마 변경

```mermaid
sequenceDiagram
    participant Client
    participant CSP as CommonSchemaProcessor
    participant SAGA as SagaManager
    participant API as 원본 테넌트 REST API
    participant DSB as 대상 테넌트 DB<br/>(공통 스키마 접근 가능)

    Client->>CSP: processWithTenantChanges(request)
    CSP->>API: 원본 테넌트 데이터 REST API 조회
    CSP->>DSB: 대상 테넌트 데이터 조회
    CSP->>SAGA: startSaga(sagaDefinition)
    SAGA->>DSB: Step 1: 공통 스키마 로컬 트랜잭션 (대상 테넌트 connection 사용)
    SAGA->>API: Step 2: 원본 테넌트 REST API 변경 호출
    alt API 실패
        SAGA->>DSB: 보상: 공통 스키마 롤백
    end
    CSP-->>Client: SagaResult
```

#### 수납 처리 (공통 스키마 단일 트랜잭션)

수납 처리와 같이 공통 스키마 데이터만 변경하는 경우, 빌링 데이터가 공통 스키마에 위치하므로 단일 트랜잭션으로 처리한다. 이 경우 SAGA 패턴이 불필요하다. 공통 스키마는 모든 테넌트 connection에서 접근 가능하므로, 요청의 sourceTenant connection을 사용하여 공통 스키마 변경을 수행한다.

### 5. SAGA Manager

SAGA 패턴을 구현하는 내부 컴포넌트. 크로스테넌트 트랜잭션과 공통 스키마 변경에서 공통으로 사용한다.

```java
/**
 * SAGA 실행 엔진 (multi-tenant-internal.jar)
 */
public interface SagaManager {

    /** SAGA 실행 */
    SagaResult execute(SagaDefinition definition);

    /** SAGA 상태 조회 */
    SagaStatus getStatus(String sagaId);
}

/**
 * SAGA 정의
 */
@Data
public class SagaDefinition {
    private String sagaId;
    private List<SagaStep> steps;
}

@Data
public class SagaStep {
    private String stepName;
    private String targetTenant;
    private SagaAction action;          // 정방향 액션
    private SagaAction compensationAction; // 보상 액션
    private RetryPolicy retryPolicy;    // 재시도 정책 (REST API용)
}
```

SAGA Manager는 다음 전략을 따른다:
- **실행 순서**: SagaDefinition에 정의된 Step 순서대로 실행
- **보상 순서**: 실패 시 이미 완료된 Step의 역순으로 보상 트랜잭션 실행
- **재시도**: REST API 호출 시 RetryPolicy에 따라 최대 3회 재시도
- **수동 복구 전환**: 보상 트랜잭션이 3회 연속 실패하면 MANUAL_RECOVERY_REQUIRED 상태로 전환
- **상태 기록**: 모든 트랜잭션 상태(시작, 진행중, 성공, 실패, 보상완료, 수동복구필요)를 메타 스키마에 기록


## 데이터 모델

### 복제 설정 테이블 (메타 스키마)

```sql
-- 복제 규칙 정의
CREATE TABLE REPL_CONFIG (
    CONFIG_ID        NUMBER PRIMARY KEY,
    TABLE_NAME       VARCHAR2(128) NOT NULL,    -- 복제 대상 테이블명
    REPL_ORDER       NUMBER NOT NULL,           -- 복제 순서 (삭제 시 역순)
    FILTER_CONDITION VARCHAR2(1000),            -- 필터 조건 (WHERE절)
    PK_COLUMNS       VARCHAR2(500) NOT NULL,    -- PK 컬럼 목록 (콤마 구분)
    PARENT_TABLE     VARCHAR2(128),             -- 부모 테이블명 (참조 관계)
    PARENT_FK_COLUMN VARCHAR2(128),             -- 부모 테이블 FK 컬럼
    IS_ACTIVE        CHAR(1) DEFAULT 'Y',       -- 활성 여부
    CREATED_AT       TIMESTAMP DEFAULT SYSTIMESTAMP,
    UPDATED_AT       TIMESTAMP DEFAULT SYSTIMESTAMP
);

-- 복제 설정 변경 이력
CREATE TABLE REPL_CONFIG_HISTORY (
    HISTORY_ID   NUMBER PRIMARY KEY,
    CONFIG_ID    NUMBER NOT NULL,
    CHANGE_TYPE  VARCHAR2(20) NOT NULL,         -- INSERT, UPDATE, DELETE
    BEFORE_VALUE CLOB,                          -- 변경 전 값 (JSON)
    AFTER_VALUE  CLOB,                          -- 변경 후 값 (JSON)
    CHANGED_BY   VARCHAR2(50) NOT NULL,
    CHANGED_AT   TIMESTAMP DEFAULT SYSTIMESTAMP
);
```

### SAGA 트랜잭션 관리 테이블 (메타 스키마)

```sql
-- SAGA 트랜잭션 메인
CREATE TABLE SAGA_TRANSACTION (
    SAGA_ID          VARCHAR2(36) PRIMARY KEY,  -- UUID
    TRANSACTION_TYPE VARCHAR2(50) NOT NULL,      -- REPLICATION, CROSS_TENANT, COMMON_SCHEMA
    STATUS           VARCHAR2(30) NOT NULL,      -- STARTED, IN_PROGRESS, SUCCESS, FAILED, COMPENSATED, MANUAL_RECOVERY_REQUIRED
    SOURCE_TENANT    VARCHAR2(50) NOT NULL,
    TARGET_TENANT    VARCHAR2(50),
    CONTRACT_ID      VARCHAR2(50),
    STARTED_AT       TIMESTAMP DEFAULT SYSTIMESTAMP,
    COMPLETED_AT     TIMESTAMP,
    ERROR_MESSAGE    VARCHAR2(2000)
);

-- SAGA Step 실행 이력
CREATE TABLE SAGA_STEP_LOG (
    STEP_LOG_ID      NUMBER PRIMARY KEY,
    SAGA_ID          VARCHAR2(36) NOT NULL,
    STEP_NAME        VARCHAR2(100) NOT NULL,
    STEP_ORDER       NUMBER NOT NULL,
    TARGET_TENANT    VARCHAR2(50) NOT NULL,
    STATUS           VARCHAR2(30) NOT NULL,      -- PENDING, EXECUTING, SUCCESS, FAILED, COMPENSATING, COMPENSATED, COMPENSATION_FAILED
    RETRY_COUNT      NUMBER DEFAULT 0,
    STARTED_AT       TIMESTAMP,
    COMPLETED_AT     TIMESTAMP,
    ERROR_MESSAGE    VARCHAR2(2000),
    CONSTRAINT FK_SAGA_STEP FOREIGN KEY (SAGA_ID) REFERENCES SAGA_TRANSACTION(SAGA_ID)
);
```

### 복제 이력 테이블 (메타 스키마)

```sql
-- 복제/삭제 실행 이력
CREATE TABLE REPL_EXECUTION_LOG (
    EXECUTION_ID   NUMBER PRIMARY KEY,
    SAGA_ID        VARCHAR2(36),                -- 연관 SAGA ID
    OPERATION_TYPE VARCHAR2(20) NOT NULL,        -- REPLICATE, DELETE
    SOURCE_TENANT  VARCHAR2(50) NOT NULL,
    TARGET_TENANT  VARCHAR2(50) NOT NULL,
    CONTRACT_ID    VARCHAR2(50) NOT NULL,
    TABLE_NAME     VARCHAR2(128) NOT NULL,
    RECORD_COUNT   NUMBER DEFAULT 0,
    STATUS         VARCHAR2(20) NOT NULL,        -- SUCCESS, FAILED, ROLLED_BACK
    STARTED_AT     TIMESTAMP DEFAULT SYSTIMESTAMP,
    COMPLETED_AT   TIMESTAMP,
    ERROR_MESSAGE  VARCHAR2(2000)
);
```

### 주요 DTO 모델

```java
@Data
@Builder
public class ReplicationRequest {
    private String sourceTenant;
    private String targetTenant;
    private String contractId;
    private String consentType;  // BUSINESS_PROCESSING, INFO_PROVISION
}

@Data
@Builder
public class ReplicationResult {
    private String sagaId;
    private boolean success;
    private int totalRecordCount;
    private List<TableReplicationDetail> tableDetails;
    private String errorMessage;
}

@Data
@Builder
public class TableReplicationDetail {
    private String tableName;
    private int recordCount;
    private String status;  // SUCCESS, FAILED, ROLLED_BACK
}

@Data
@Builder
public class ReplicationRule {
    private Long configId;
    private String tableName;
    private int replicationOrder;
    private String filterCondition;
    private String pkColumns;
    private String parentTable;
    private String parentFkColumn;
    private boolean active;
}

@Data
@Builder
public class CrossTenantTransactionRequest {
    private String sourceTenant;
    private String targetTenant;
    private String contractId;
    private String operationType;           // 옵션 1 or 옵션 2
    private List<TenantOperation> operations;
}

@Data
@Builder
public class TenantOperation {
    private String targetTenant;
    private String operationName;
    private Map<String, Object> parameters;
    private TenantOperation compensationOperation;
}

@Data
@Builder
public class SagaResult {
    private String sagaId;
    private SagaStatus status;  // SUCCESS, COMPENSATED, MANUAL_RECOVERY_REQUIRED
    private List<StepResult> stepResults;
    private String errorMessage;
}

public enum SagaStatus {
    STARTED, IN_PROGRESS, SUCCESS, FAILED, COMPENSATED, MANUAL_RECOVERY_REQUIRED
}

@Data
@Builder
public class CommonSchemaRequest {
    private String sourceTenant;
    private String targetTenant;
    private String contractId;
    private String operationType;  // PAYMENT, BILLING 등
    private Map<String, Object> parameters;
}

@Data
@Builder
public class CommonSchemaSagaRequest {
    private CommonSchemaRequest commonSchemaRequest;
    private List<TenantOperation> tenantOperations;
    private String implementationOption;  // REPLICATION, REST_API
}
```

### 크로스테넌트 트랜잭션 대안 비교

| 방식 | 장점 | 단점 | 적합한 경우 |
|------|------|------|------------|
| **SAGA (Choreography)** | 컴포넌트 간 느슨한 결합, 이벤트 기반 | 흐름 추적 어려움, 디버깅 복잡 | 마이크로서비스 환경 |
| **SAGA (Orchestration)** | 중앙 집중 제어, 흐름 명확, 모니터링 용이 | Coordinator 단일 장애점 가능 | **모듈러 모놀리스 환경 (권장)** |
| **TCC (Try-Confirm-Cancel)** | 리소스 예약 가능, 격리 수준 높음 | 구현 복잡도 높음, 모든 서비스에 TCC 인터페이스 필요 | 리소스 예약이 중요한 경우 |
| **XA (2PC)** | 강한 일관성 보장 | 성능 저하, DB 간 분산 트랜잭션 필요, Oracle 라이선스 이슈 | 동일 DB 인스턴스 내 |

**설계 결정**: Orchestration 기반 SAGA 패턴을 채택한다. 모듈러 모놀리스 아키텍처에서 중앙 집중 제어가 가능하고, 트랜잭션 흐름 추적과 모니터링이 용이하며, 기존 컴포넌트 구조와 자연스럽게 통합된다.


## 정합성 속성 (Correctness Properties)

*속성(Property)은 시스템의 모든 유효한 실행에서 참이어야 하는 특성 또는 동작이다. 속성은 사람이 읽을 수 있는 명세와 기계가 검증할 수 있는 정합성 보장 사이의 다리 역할을 한다.*

### Property 1: 복제 데이터 동등성

*임의의* 계약 데이터와 테넌트 쌍에 대해, 복제 실행 후 대상 테넌트의 복제 데이터는 원본 테넌트의 원본 데이터와 동일해야 한다 (Replication Config에 정의된 모든 테이블에 대해).

**Validates: Requirements 1.1, 1.2**

### Property 2: 복제-삭제 라운드트립

*임의의* 계약 데이터에 대해, 복제를 실행한 후 삭제를 실행하면 대상 테넌트에 해당 계약과 관련된 복제 데이터가 존재하지 않아야 한다.

**Validates: Requirements 1.1, 2.1**

### Property 3: 복제 시 참조 무결성 유지

*임의의* 부모-자식 관계가 있는 테이블 데이터에 대해, 복제 후 대상 테넌트에서 모든 자식 레코드의 FK가 유효한 부모 레코드를 참조해야 한다.

**Validates: Requirements 1.4**

### Property 4: 삭제 순서는 복제 순서의 역순

*임의의* Replication Config에 대해, 삭제 시 실행되는 테이블 순서는 복제 시 실행되는 테이블 순서의 정확한 역순이어야 한다.

**Validates: Requirements 2.2**

### Property 5: 활성 업무 참조 시 삭제 거부

*임의의* 복제 데이터에 대해, 해당 데이터를 참조하는 활성 업무가 존재하면 삭제 요청은 거부되어야 하고, 참조 중인 업무 목록이 반환되어야 한다.

**Validates: Requirements 2.5, 2.6**

### Property 6: 작업 결과 로깅 완전성

*임의의* 복제, 삭제, 또는 크로스테넌트 트랜잭션 작업에 대해, 작업 완료 후 로그에는 반드시 성공/실패 상태, 처리 건수, 대상 테이블 목록이 포함되어야 한다.

**Validates: Requirements 1.5, 2.3, 3.5**

### Property 7: 오류 시 롤백 보장

*임의의* 복제 또는 삭제 작업에서 N번째 테이블 처리 중 오류가 발생하면, 1번째부터 N-1번째까지 이미 처리된 데이터가 모두 롤백되어야 한다.

**Validates: Requirements 1.6, 2.4**

### Property 8: 설정 동적 반영

*임의의* Replication Config 변경에 대해, 변경 후 복제를 실행하면 새로운 설정이 즉시 반영되어야 한다 (애플리케이션 재시작 없이).

**Validates: Requirements 1.3, 5.2**

### Property 9: 원본 테넌트 변경 원칙

*임의의* 크로스테넌트 변경 요청에 대해 (옵션 1, 옵션 2 모두), 원본 테넌트의 데이터 변경은 항상 원본 테넌트 스키마에 반영되어야 한다.

**Validates: Requirements 3.2, 3.7**

### Property 10: SAGA 보상 트랜잭션 복원

*임의의* SAGA 트랜잭션(크로스테넌트 또는 공통 스키마)에서 특정 Step이 실패하면, 보상 트랜잭션 실행 후 모든 관련 스키마의 데이터가 트랜잭션 시작 전 상태와 동일해야 한다.

**Validates: Requirements 3.4, 4.4**

### Property 11: REST API 재시도 정책

*임의의* REST API 호출 실패에 대해, 재시도 횟수는 최대 3회이며, 3회 실패 후에는 보상 트랜잭션이 실행되어야 한다.

**Validates: Requirements 3.9**

### Property 12: 보상 실패 시 수동 복구 전환

*임의의* 보상 트랜잭션이 3회 연속 실패하면, 해당 트랜잭션은 수동복구필요(MANUAL_RECOVERY_REQUIRED) 상태로 전환되고, 운영자 알림이 발송되며, 복구에 필요한 정보(트랜잭션 ID, 실패 단계, 관련 데이터)가 제공되어야 한다.

**Validates: Requirements 3.10, 6.2, 6.4**

### Property 13: 크로스테넌트 조회 완전성 (옵션 1)

*임의의* 업무처리동의가 유효한 계약에 대해, 대상 테넌트에서 크로스테넌트 조회를 실행하면 원본 테넌트의 복제 데이터와 대상 테넌트의 데이터가 모두 포함된 결과가 반환되어야 한다.

**Validates: Requirements 3.1**

### Property 14: 크로스테넌트 조회 완전성 (옵션 2)

*임의의* 업무처리동의가 유효한 계약에 대해, REST API를 통한 크로스테넌트 조회 결과는 원본 테넌트의 실제 데이터와 동일해야 한다.

**Validates: Requirements 3.6**

### Property 15: 공통 스키마 단일 트랜잭션 원자성

*임의의* 공통 스키마만 변경하는 작업(수납 처리 등)에서 오류가 발생하면, 공통 스키마의 모든 변경이 롤백되어야 한다 (부분 반영 없음).

**Validates: Requirements 4.2, 4.6, 4.8**

### Property 16: 공통 스키마 데이터 출처 기록

*임의의* 공통 스키마 변경에 대해, 변경된 데이터에는 원본 테넌트와 대상 테넌트의 출처 정보가 명확히 구분되어 기록되어야 한다.

**Validates: Requirements 4.9**

### Property 17: 설정 변경 이력 기록

*임의의* Replication Config 변경에 대해, 변경 이력(변경 전 값, 변경 후 값, 변경자, 변경 시각)이 기록되어야 한다.

**Validates: Requirements 5.4**

### Property 18: 유효하지 않은 설정 거부

*임의의* 유효하지 않은 Replication Config(존재하지 않는 테이블명, 순환 참조, 중복 순서 등)에 대해, 설정 적용이 거부되고 유효성 검증 실패 사유가 반환되어야 한다.

**Validates: Requirements 5.5**

### Property 19: 트랜잭션 상태 기록 완전성

*임의의* 크로스테넌트 트랜잭션에 대해, 트랜잭션의 모든 상태 전이(시작→진행중→성공/실패→보상완료/수동복구필요)가 기록되어야 한다.

**Validates: Requirements 6.1**


## 오류 처리

### 오류 분류

| 오류 유형 | 설명 | 처리 방식 |
|-----------|------|-----------|
| **복제 오류** | 데이터 복제/삭제 중 DB 오류, 데이터 정합성 오류 | 즉시 중단 + 롤백 + 로깅 |
| **SAGA Step 실패** | 개별 SAGA Step 실행 실패 | 보상 트랜잭션 실행 |
| **REST API 호출 실패** | 네트워크 오류, 타임아웃, 서버 오류 | 최대 3회 재시도 → 보상 트랜잭션 |
| **보상 트랜잭션 실패** | 보상 트랜잭션 자체의 실패 | 3회 연속 실패 시 수동 복구 전환 + 운영자 알림 |
| **설정 유효성 오류** | 잘못된 Replication Config 입력 | 설정 적용 거부 + 실패 사유 반환 |
| **활성 업무 참조 오류** | 삭제 대상 데이터를 참조하는 활성 업무 존재 | 삭제 거부 + 참조 업무 목록 반환 |

### 오류 처리 흐름

```mermaid
stateDiagram-v2
    [*] --> 작업실행
    작업실행 --> 성공: 정상 완료
    작업실행 --> 오류발생: 예외 발생
    
    오류발생 --> 재시도: REST API 오류
    재시도 --> 작업실행: 재시도 횟수 < 3
    재시도 --> 보상트랜잭션: 재시도 횟수 >= 3
    
    오류발생 --> 롤백: 복제/삭제 오류
    오류발생 --> 보상트랜잭션: SAGA Step 실패
    
    보상트랜잭션 --> 보상완료: 보상 성공
    보상트랜잭션 --> 보상재시도: 보상 실패
    보상재시도 --> 보상트랜잭션: 보상 실패 횟수 < 3
    보상재시도 --> 수동복구: 보상 3회 연속 실패
    
    수동복구 --> 운영자알림
    
    성공 --> [*]
    롤백 --> [*]
    보상완료 --> [*]
    운영자알림 --> [*]
```

### 예외 처리 전략

1. **Checked Exception**: 비즈니스 로직 오류 (활성 업무 참조, 설정 유효성 등)는 명시적 예외로 처리
2. **Runtime Exception**: 시스템 오류 (DB 연결 실패, 네트워크 오류 등)는 런타임 예외로 처리하되, SAGA Manager에서 포착하여 보상 트랜잭션 실행
3. **로깅**: 모든 오류는 트랜잭션 ID, 실패 단계, 오류 메시지를 포함하여 로깅

## 테스트 전략

### 이중 테스트 접근법

본 프로젝트는 단위 테스트와 속성 기반 테스트(Property-Based Testing)를 병행한다.

- **단위 테스트**: 특정 예제, 엣지 케이스, 오류 조건 검증
- **속성 기반 테스트**: 모든 입력에 대해 보편적 속성 검증
- 두 방식은 상호 보완적이며, 함께 사용하여 포괄적 커버리지를 달성한다

### 속성 기반 테스트 설정

- **라이브러리**: [jqwik](https://jqwik.net/) (Java용 속성 기반 테스트 라이브러리)
- **최소 반복 횟수**: 속성 테스트당 100회 이상
- **태그 형식**: `Feature: multi-tenant-poc, Property {번호}: {속성 설명}`
- **각 정합성 속성은 하나의 속성 기반 테스트로 구현**

### 단위 테스트 범위

| 테스트 대상 | 테스트 내용 |
|------------|------------|
| ReplicationEngine | 복제/삭제 정상 흐름, 빈 데이터 복제, 단일 테이블 복제 |
| ReplicationConfig | 설정 CRUD, 설정 구조 검증 (요구사항 1.7, 5.3) |
| CrossTenantCoordinator | 트랜잭션 이력 조회 인터페이스 (요구사항 6.3) |
| SagaManager | SAGA 정상 흐름, 단일 Step SAGA |
| CommonSchemaProcessor | 수납 처리 단일 트랜잭션 |

### 속성 기반 테스트 범위

각 정합성 속성(Property 1~19)에 대해 하나의 속성 기반 테스트를 작성한다. 주요 테스트 예시:

```java
// Feature: multi-tenant-poc, Property 2: 복제-삭제 라운드트립
@Property(tries = 100)
void replicateThenDeleteShouldLeaveNoData(
    @ForAll("contractData") ContractData contractData,
    @ForAll("tenantPair") TenantPair tenantPair
) {
    // 복제 실행
    replicationEngine.replicate(new ReplicationRequest(
        tenantPair.source(), tenantPair.target(), contractData.contractId()));
    
    // 삭제 실행
    replicationEngine.deleteReplicated(new ReplicationDeleteRequest(
        tenantPair.source(), tenantPair.target(), contractData.contractId()));
    
    // 대상 테넌트에 복제 데이터가 없어야 함
    assertThat(targetTenantHasReplicatedData(tenantPair.target(), contractData.contractId()))
        .isFalse();
}

// Feature: multi-tenant-poc, Property 4: 삭제 순서는 복제 순서의 역순
@Property(tries = 100)
void deleteOrderShouldBeReverseOfReplicationOrder(
    @ForAll("replicationConfig") List<ReplicationRule> config
) {
    List<String> replicationOrder = config.stream()
        .sorted(Comparator.comparingInt(ReplicationRule::getReplicationOrder))
        .map(ReplicationRule::getTableName)
        .toList();
    
    List<String> deleteOrder = replicationEngine.resolveDeleteOrder(config);
    
    List<String> expectedDeleteOrder = new ArrayList<>(replicationOrder);
    Collections.reverse(expectedDeleteOrder);
    
    assertThat(deleteOrder).isEqualTo(expectedDeleteOrder);
}

// Feature: multi-tenant-poc, Property 11: REST API 재시도 정책
@Property(tries = 100)
void restApiRetryShouldNotExceedThreeAttempts(
    @ForAll("failingApiCall") ApiCallScenario scenario
) {
    SagaResult result = sagaManager.execute(scenario.sagaDefinition());
    
    assertThat(scenario.actualRetryCount()).isLessThanOrEqualTo(3);
    if (scenario.allRetriesFailed()) {
        assertThat(result.getStatus()).isIn(SagaStatus.COMPENSATED, SagaStatus.MANUAL_RECOVERY_REQUIRED);
    }
}
```

### 테스트 데이터 생성기 (Arbitrary)

jqwik의 Arbitrary를 활용하여 테스트 데이터를 생성한다:

- **ContractData**: 임의의 계약 ID, 계약 정보, 파생 데이터
- **TenantPair**: 임의의 원본/대상 테넌트 쌍
- **ReplicationRule**: 임의의 복제 규칙 (테이블명, 순서, 필터 조건, FK 관계)
- **SagaDefinition**: 임의의 SAGA 정의 (Step 목록, 보상 액션)
- **InvalidConfig**: 유효하지 않은 설정 (존재하지 않는 테이블, 순환 참조 등)

### 통합 테스트

- 실제 Oracle DB (또는 H2 호환 모드)를 사용한 복제/삭제 통합 테스트
- 다중 DataSource 환경에서의 SAGA 트랜잭션 통합 테스트
- REST API Mock을 활용한 옵션 2 통합 테스트
