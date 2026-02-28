# 구현 계획: 멀티테넌트 POC

## 개요

유무선 통신 빌링 시스템의 DB 스키마 분리 기반 멀티테넌시 환경에서 테넌트 간 데이터 복제, 삭제, 크로스테넌트 트랜잭션 처리, 공통 스키마 변경 처리를 구현한다. Java 25, Spring Boot 4.0.1, MyBatis, Oracle, Gradle 9.2 기반으로 modular monolithic 아키텍처에 맞춰 multi-tenant-api, multi-tenant-core, multi-tenant-internal 3개 jar 구조로 개발한다.

## Tasks

- [x] 1. 프로젝트 구조 및 공통 모델 설정
  - [x] 1.1 Gradle 멀티모듈 프로젝트 구조 생성
    - multi-tenant-api, multi-tenant-core, multi-tenant-internal 3개 서브모듈 생성
    - build.gradle에 Spring Boot 4.0.1, MyBatis, Oracle, Lombok, jqwik 의존성 설정
    - 모듈 간 의존성 설정 (core → api, internal → core)
    - _Requirements: 설계 문서 컴포넌트 배치_

  - [x] 1.2 공통 DTO 및 Enum 모델 생성 (multi-tenant-api)
    - ReplicationRequest, ReplicationResult, TableReplicationDetail 생성
    - ReplicationDeleteRequest 생성
    - ReplicationRule, ValidationResult, ConfigChangeHistory 생성
    - CrossTenantTransactionRequest, CrossTenantQueryRequest, CrossTenantQueryResult 생성
    - TenantOperation, SagaResult, SagaStatus enum 생성
    - CommonSchemaRequest, CommonSchemaSagaRequest, CommonSchemaResult 생성
    - TransactionStatus, TransactionHistory, TransactionHistoryQuery 생성
    - _Requirements: 1.1, 2.1, 3.1, 4.1_

  - [x] 1.3 서비스 인터페이스 정의 (multi-tenant-api)
    - ReplicationService 인터페이스 (replicate, deleteReplicated)
    - ReplicationConfigService 인터페이스 (getReplicationRules, saveReplicationRule, validateConfig, getChangeHistory)
    - CrossTenantService 인터페이스 (queryReplicated, queryViaApi, executeTransaction, getTransactionStatus, getTransactionHistory)
    - CommonSchemaService 인터페이스 (processSingleTransaction, processWithTenantChanges)
    - _Requirements: 1.1, 2.1, 3.1, 3.6, 4.1, 5.1, 6.3_

- [x] 2. 데이터 소스 라우팅 및 메타 스키마 설정
  - [x] 2.1 TenantDataSourceRouter 구현 (multi-tenant-internal)
    - AbstractRoutingDataSource를 확장하여 테넌트 ID 기반 DataSource 동적 라우팅
    - 테넌트별 독립적인 SqlSessionFactory 및 트랜잭션 매니저 구성
    - 공통 스키마는 테넌트 connection에서 접근 가능하므로 별도 DataSource 불필요
    - _Requirements: 3.1, 3.6, 4.1, 4.5_

  - [x] 2.2 메타 스키마 DDL 및 MyBatis 매퍼 생성
    - REPL_CONFIG, REPL_CONFIG_HISTORY 테이블 DDL 작성
    - SAGA_TRANSACTION, SAGA_STEP_LOG 테이블 DDL 작성
    - REPL_EXECUTION_LOG 테이블 DDL 작성
    - 각 테이블에 대한 MyBatis Mapper XML 및 인터페이스 작성
    - _Requirements: 1.5, 2.3, 5.1, 6.1_

- [x] 3. Checkpoint - 프로젝트 구조 및 기반 코드 검증
  - Ensure all tests pass, ask the user if questions arise.

- [x] 4. Replication Config 구현
  - [x] 4.1 ReplicationConfigService 구현체 작성 (multi-tenant-core)
    - getReplicationRules: 계약 ID 기반 복제 규칙 조회 (캐시 적용)
    - saveReplicationRule: 복제 규칙 저장 및 캐시 갱신
    - validateConfig: 설정 유효성 검증 (존재하지 않는 테이블명, 순환 참조, 중복 순서 검증)
    - getChangeHistory: 설정 변경 이력 조회
    - 설정 변경 시 REPL_CONFIG_HISTORY에 변경 이력 자동 기록
    - _Requirements: 1.2, 1.3, 1.7, 5.1, 5.2, 5.3, 5.4, 5.5_

  - [x]* 4.2 Property 8 속성 테스트: 설정 동적 반영
    - **Property 8: 설정 동적 반영**
    - 임의의 Replication Config 변경 후 복제 실행 시 새로운 설정이 즉시 반영되는지 검증
    - **Validates: Requirements 1.3, 5.2**

  - [x]* 4.3 Property 17 속성 테스트: 설정 변경 이력 기록
    - **Property 17: 설정 변경 이력 기록**
    - 임의의 Replication Config 변경 시 변경 이력(변경 전/후 값, 변경자, 변경 시각)이 기록되는지 검증
    - **Validates: Requirements 5.4**

  - [x]* 4.4 Property 18 속성 테스트: 유효하지 않은 설정 거부
    - **Property 18: 유효하지 않은 설정 거부**
    - 임의의 유효하지 않은 설정(존재하지 않는 테이블명, 순환 참조, 중복 순서)에 대해 설정 적용 거부 및 실패 사유 반환 검증
    - **Validates: Requirements 5.5**

  - [x]* 4.5 ReplicationConfig 단위 테스트
    - 설정 CRUD 정상 흐름 테스트
    - 설정 구조 검증 테스트 (요구사항 1.7, 5.3: 복제 순서, 필터 조건, PK 매핑, 연관 테이블 관계)
    - _Requirements: 1.7, 5.3_

- [x] 5. Replication Engine 구현 - 복제
  - [x] 5.1 ReplicationEngine 복제 로직 구현 (multi-tenant-core)
    - ReplicationConfig에서 복제 규칙 조회
    - 테이블 순서대로 원본 테넌트 데이터 SELECT → 대상 테넌트 INSERT
    - 필터 조건 적용
    - 참조 무결성 유지 (부모 테이블 먼저 복제)
    - 복제 결과(성공/실패, 복제 건수, 대상 테이블 목록) 로깅
    - REPL_EXECUTION_LOG에 실행 이력 기록
    - _Requirements: 1.1, 1.2, 1.4, 1.5, 1.7_

  - [x] 5.2 복제 오류 시 롤백 처리 구현
    - 복제 중 오류 발생 시 이미 복제된 데이터 롤백
    - 오류 내용 로깅
    - _Requirements: 1.6_

  - [x]* 5.3 Property 1 속성 테스트: 복제 데이터 동등성
    - **Property 1: 복제 데이터 동등성**
    - 임의의 계약 데이터와 테넌트 쌍에 대해 복제 후 대상 테넌트 데이터가 원본과 동일한지 검증
    - **Validates: Requirements 1.1, 1.2**

  - [x]* 5.4 Property 3 속성 테스트: 복제 시 참조 무결성 유지
    - **Property 3: 복제 시 참조 무결성 유지**
    - 임의의 부모-자식 관계 테이블 데이터에 대해 복제 후 FK 유효성 검증
    - **Validates: Requirements 1.4**

  - [x]* 5.5 Property 6 속성 테스트: 작업 결과 로깅 완전성
    - **Property 6: 작업 결과 로깅 완전성**
    - 임의의 복제/삭제/크로스테넌트 트랜잭션 작업 후 로그에 성공/실패 상태, 처리 건수, 대상 테이블 목록 포함 검증
    - **Validates: Requirements 1.5, 2.3, 3.5**

  - [x]* 5.6 Property 7 속성 테스트: 오류 시 롤백 보장
    - **Property 7: 오류 시 롤백 보장**
    - 임의의 복제/삭제 작업에서 N번째 테이블 오류 시 1~N-1번째 데이터 롤백 검증
    - **Validates: Requirements 1.6, 2.4**

  - [x]* 5.7 ReplicationEngine 복제 단위 테스트
    - 정상 복제 흐름 테스트
    - 빈 데이터 복제 테스트
    - 단일 테이블 복제 테스트
    - _Requirements: 1.1, 1.2_

- [x] 6. Replication Engine 구현 - 삭제
  - [x] 6.1 ReplicationEngine 삭제 로직 구현 (multi-tenant-core)
    - 삭제 전 활성 업무 참조 검증
    - 참조 중인 업무 존재 시 삭제 거부 및 참조 업무 목록 반환
    - ReplicationConfig 테이블 목록의 역순으로 삭제 수행
    - 삭제 결과(성공/실패, 삭제 건수, 대상 테이블 목록) 로깅
    - 삭제 중 오류 발생 시 롤백 처리
    - _Requirements: 2.1, 2.2, 2.3, 2.4, 2.5, 2.6_

  - [x]* 6.2 Property 2 속성 테스트: 복제-삭제 라운드트립
    - **Property 2: 복제-삭제 라운드트립**
    - 임의의 계약 데이터에 대해 복제 후 삭제 시 대상 테넌트에 복제 데이터가 없는지 검증
    - **Validates: Requirements 1.1, 2.1**

  - [x]* 6.3 Property 4 속성 테스트: 삭제 순서는 복제 순서의 역순
    - **Property 4: 삭제 순서는 복제 순서의 역순**
    - 임의의 Replication Config에 대해 삭제 테이블 순서가 복제 순서의 정확한 역순인지 검증
    - **Validates: Requirements 2.2**

  - [x]* 6.4 Property 5 속성 테스트: 활성 업무 참조 시 삭제 거부
    - **Property 5: 활성 업무 참조 시 삭제 거부**
    - 임의의 복제 데이터에 대해 활성 업무 참조 존재 시 삭제 거부 및 참조 업무 목록 반환 검증
    - **Validates: Requirements 2.5, 2.6**

- [x] 7. Checkpoint - 복제 엔진 및 설정 관리 검증
  - Ensure all tests pass, ask the user if questions arise.

- [x] 8. SAGA Manager 구현
  - [x] 8.1 SagaManager 핵심 로직 구현 (multi-tenant-internal)
    - SagaDefinition, SagaStep, SagaAction, RetryPolicy 내부 모델 구현
    - SagaDefinition에 정의된 Step 순서대로 실행
    - 실패 시 이미 완료된 Step의 역순으로 보상 트랜잭션 실행
    - REST API 호출 시 RetryPolicy에 따라 최대 3회 재시도
    - 보상 트랜잭션 3회 연속 실패 시 MANUAL_RECOVERY_REQUIRED 상태 전환
    - 모든 트랜잭션 상태(시작, 진행중, 성공, 실패, 보상완료, 수동복구필요)를 SAGA_TRANSACTION, SAGA_STEP_LOG에 기록
    - _Requirements: 3.3, 3.4, 3.8, 3.9, 3.10, 6.1, 6.4_

  - [x] 8.2 운영자 알림 발송 기능 구현
    - 수동복구필요 상태 전환 시 운영자 알림 발송
    - 복구에 필요한 정보(트랜잭션 ID, 실패 단계, 관련 데이터) 제공
    - _Requirements: 3.10, 6.2_

  - [x]* 8.3 Property 10 속성 테스트: SAGA 보상 트랜잭션 복원
    - **Property 10: SAGA 보상 트랜잭션 복원**
    - 임의의 SAGA 트랜잭션에서 Step 실패 시 보상 후 모든 스키마 데이터가 시작 전 상태와 동일한지 검증
    - **Validates: Requirements 3.4, 4.4**

  - [x]* 8.4 Property 11 속성 테스트: REST API 재시도 정책
    - **Property 11: REST API 재시도 정책**
    - 임의의 REST API 호출 실패에 대해 재시도 최대 3회, 이후 보상 트랜잭션 실행 검증
    - **Validates: Requirements 3.9**

  - [x]* 8.5 Property 12 속성 테스트: 보상 실패 시 수동 복구 전환
    - **Property 12: 보상 실패 시 수동 복구 전환**
    - 임의의 보상 트랜잭션 3회 연속 실패 시 MANUAL_RECOVERY_REQUIRED 전환, 운영자 알림, 복구 정보 제공 검증
    - **Validates: Requirements 3.10, 6.2, 6.4**

  - [x]* 8.6 Property 19 속성 테스트: 트랜잭션 상태 기록 완전성
    - **Property 19: 트랜잭션 상태 기록 완전성**
    - 임의의 크로스테넌트 트랜잭션에 대해 모든 상태 전이가 기록되는지 검증
    - **Validates: Requirements 6.1**

  - [x]* 8.7 SagaManager 단위 테스트
    - SAGA 정상 흐름 테스트 (모든 Step 성공)
    - 단일 Step SAGA 테스트
    - _Requirements: 3.3, 3.8_

- [x] 9. Cross Tenant Coordinator 구현
  - [x] 9.1 크로스테넌트 조회 구현 (multi-tenant-core)
    - queryReplicated: 옵션 1 - 대상 테넌트에서 복제 데이터와 로컬 데이터 함께 조회
    - queryViaApi: 옵션 2 - REST API를 통해 원본 테넌트 데이터 조회
    - _Requirements: 3.1, 3.6_

  - [x] 9.2 크로스테넌트 트랜잭션 실행 구현 (multi-tenant-core)
    - executeTransaction: SagaManager를 활용한 크로스테넌트 변경 실행
    - 옵션 1: 대상 테넌트 변경 → 원본 테넌트 변경 (로컬 DB)
    - 옵션 2: 대상 테넌트 로컬 변경 → 원본 테넌트 REST API 호출
    - 원본 테넌트 데이터 변경은 항상 원본 테넌트 스키마에 반영
    - 트랜잭션 결과(성공/실패/보상완료) 및 각 테넌트별 처리 내역 로깅
    - _Requirements: 3.2, 3.3, 3.4, 3.5, 3.7, 3.8, 3.9_

  - [x] 9.3 트랜잭션 상태 및 이력 조회 구현 (multi-tenant-core)
    - getTransactionStatus: 트랜잭션 상태 조회
    - getTransactionHistory: 트랜잭션 이력 조회 인터페이스
    - _Requirements: 6.1, 6.3_

  - [x]* 9.4 Property 9 속성 테스트: 원본 테넌트 변경 원칙
    - **Property 9: 원본 테넌트 변경 원칙**
    - 임의의 크로스테넌트 변경 요청에 대해 원본 테넌트 데이터 변경이 항상 원본 스키마에 반영되는지 검증
    - **Validates: Requirements 3.2, 3.7**

  - [x]* 9.5 Property 13 속성 테스트: 크로스테넌트 조회 완전성 (옵션 1)
    - **Property 13: 크로스테넌트 조회 완전성 (옵션 1)**
    - 임의의 업무처리동의 유효 계약에 대해 복제 데이터와 대상 테넌트 데이터가 모두 포함된 결과 반환 검증
    - **Validates: Requirements 3.1**

  - [x]* 9.6 Property 14 속성 테스트: 크로스테넌트 조회 완전성 (옵션 2)
    - **Property 14: 크로스테넌트 조회 완전성 (옵션 2)**
    - 임의의 업무처리동의 유효 계약에 대해 REST API 조회 결과가 원본 데이터와 동일한지 검증
    - **Validates: Requirements 3.6**

  - [x]* 9.7 CrossTenantCoordinator 단위 테스트
    - 트랜잭션 이력 조회 인터페이스 테스트
    - _Requirements: 6.3_

- [x] 10. Checkpoint - SAGA 및 크로스테넌트 처리 검증
  - Ensure all tests pass, ask the user if questions arise.

- [x] 11. Common Schema Processor 구현
  - [x] 11.1 공통 스키마 단일 트랜잭션 처리 구현 (multi-tenant-core)
    - processSingleTransaction: 수납 처리 등 공통 스키마만 변경하는 경우 단일 트랜잭션 처리
    - 원본/대상 테넌트 데이터 출처 구분 기록
    - _Requirements: 4.2, 4.6, 4.8, 4.9_

  - [x] 11.2 공통 스키마 + 테넌트 스키마 동시 변경 구현 (multi-tenant-core)
    - processWithTenantChanges: SagaManager를 활용한 SAGA 패턴 처리
    - 옵션 1: 원본/대상 테넌트 복제 데이터 조회 → 공통 스키마 변경 → 테넌트 스키마 변경
    - 옵션 2: REST API로 원본 테넌트 데이터 조회 → 공통 스키마 로컬 트랜잭션 → 원본 테넌트 REST API 변경
    - 오류 시 보상 트랜잭션으로 공통 스키마 및 테넌트 스키마 복원
    - _Requirements: 4.1, 4.3, 4.4, 4.5, 4.7, 4.9_

  - [x]* 11.3 Property 15 속성 테스트: 공통 스키마 단일 트랜잭션 원자성
    - **Property 15: 공통 스키마 단일 트랜잭션 원자성**
    - 임의의 공통 스키마만 변경하는 작업에서 오류 시 모든 변경 롤백 검증
    - **Validates: Requirements 4.2, 4.6, 4.8**

  - [x]* 11.4 Property 16 속성 테스트: 공통 스키마 데이터 출처 기록
    - **Property 16: 공통 스키마 데이터 출처 기록**
    - 임의의 공통 스키마 변경에 대해 원본/대상 테넌트 출처 정보가 명확히 기록되는지 검증
    - **Validates: Requirements 4.9**

  - [x]* 11.5 CommonSchemaProcessor 단위 테스트
    - 수납 처리 단일 트랜잭션 정상 흐름 테스트
    - _Requirements: 4.8_

- [x] 12. 통합 연결 및 Spring 설정
  - [x] 12.1 Spring Configuration 및 Bean 등록
    - 멀티테넌트 컴포넌트 Bean 등록 (ReplicationEngine, CrossTenantCoordinator, CommonSchemaProcessor, SagaManager)
    - 다중 DataSource 설정 (tenantA, tenantB, 메타 스키마)
    - MyBatis SqlSessionFactory 다중 설정 (공통 스키마는 테넌트 connection으로 접근)
    - _Requirements: 3.1, 3.6, 4.1_

  - [x] 12.2 컴포넌트 간 연결 및 API 엔드포인트 구성
    - ReplicationService → ReplicationEngine 연결
    - CrossTenantService → CrossTenantCoordinator → SagaManager 연결
    - CommonSchemaService → CommonSchemaProcessor → SagaManager 연결
    - REST API 엔드포인트 구성 (옵션 2 원본 테넌트 API)
    - _Requirements: 3.6, 3.7, 4.5, 4.7_

- [x] 13. 최종 Checkpoint - 전체 통합 검증
  - Ensure all tests pass, ask the user if questions arise.

## Notes

- `*` 표시된 태스크는 선택 사항이며, 빠른 MVP를 위해 건너뛸 수 있습니다
- 각 태스크는 추적 가능성을 위해 특정 요구사항을 참조합니다
- Checkpoint에서 점진적 검증을 수행합니다
- 속성 테스트는 jqwik 라이브러리를 사용하여 보편적 정합성 속성을 검증합니다
- 단위 테스트는 특정 예제와 엣지 케이스를 검증합니다
