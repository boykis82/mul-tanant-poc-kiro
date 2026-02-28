# 요구사항 문서

## 소개

유무선 통신 빌링 시스템의 멀티테넌시 POC 요구사항을 정의합니다. DB 스키마 분리 방식의 멀티테넌시 환경에서 테넌트 간 업무처리동의/정보제공동의에 따른 데이터 복제, 삭제, 크로스테넌트 트랜잭션 처리, 공통 스키마 변경 처리를 다룹니다. 두 가지 구현 옵션(데이터 복제 방식, REST API 호출 방식)을 모두 고려합니다.

## 용어 정의

- **Tenant**: 빌링 시스템에서 독립된 DB 스키마를 사용하는 사업 단위. tenantA, tenantB 등으로 구분됨
- **Multi_Tenant_System**: 멀티테넌시 POC 시스템 전체를 지칭
- **Replication_Engine**: 테넌트 간 데이터 복제를 수행하는 엔진 컴포넌트
- **Replication_Config**: 복제 대상 테이블 목록과 복제 규칙을 정의하는 설정 저장소
- **Cross_Tenant_Coordinator**: 크로스테넌트 트랜잭션을 조율하는 컴포넌트
- **Common_Schema_Processor**: 공통 스키마에 대한 변경 처리를 수행하는 컴포넌트
- **업무처리동의**: 원본 테넌트(tenantA)의 계약 정보를 대상 테넌트(tenantB)에서 조회·처리할 수 있도록 허용하는 동의
- **정보제공동의**: 원본 테넌트의 정보를 대상 테넌트에 제공하는 것에 대한 동의
- **원본_테넌트**: 계약 정보의 원본이 존재하는 테넌트 (예: tenantA)
- **대상_테넌트**: 업무처리동의를 통해 데이터를 복제받거나 조회하는 테넌트 (예: tenantB)
- **공통_스키마**: 테넌트에 종속되지 않는 공통 데이터(빌링 데이터 등)가 위치하는 DB 스키마
- **SAGA**: 분산 트랜잭션을 보상 트랜잭션 체인으로 관리하는 패턴

## 요구사항

### 요구사항 1: 업무처리동의 시 데이터 복제

**사용자 스토리:** 운영자로서, 업무처리동의가 발생하면 원본 테넌트의 계약 정보와 파생 데이터가 대상 테넌트로 자동 복제되기를 원합니다. 이를 통해 대상 테넌트에서 해당 계약에 대한 업무를 처리할 수 있습니다.

#### 인수 조건

1. WHEN 업무처리동의가 승인되면, THE Replication_Engine SHALL 원본_테넌트의 계약 정보와 해당 계약으로부터 파생되는 모든 데이터를 대상_테넌트 스키마로 복제한다.
2. THE Replication_Engine SHALL Replication_Config에 정의된 테이블 목록을 기반으로 복제 대상 테이블을 결정한다.
3. WHEN 복제 대상 테이블이 추가되면, THE Replication_Config SHALL 프로그램 변경 없이 설정 변경만으로 새로운 테이블을 복제 대상에 포함시킨다.
4. THE Replication_Engine SHALL 복제 시 원본_테넌트의 데이터와 대상_테넌트의 복제 데이터 간 참조 무결성을 유지한다.
5. WHEN 복제가 완료되면, THE Replication_Engine SHALL 복제 결과(성공/실패, 복제 건수, 대상 테이블 목록)를 로그에 기록한다.
6. IF 복제 중 오류가 발생하면, THEN THE Replication_Engine SHALL 복제를 중단하고 이미 복제된 데이터를 롤백한 후 오류 내용을 로그에 기록한다.
7. THE Replication_Config SHALL 테이블별 복제 순서, 필터 조건, 연관 테이블 관계를 설정으로 정의할 수 있도록 지원한다.

### 요구사항 2: 업무처리동의 철회 시 복제 데이터 삭제

**사용자 스토리:** 운영자로서, 업무처리동의가 철회되면 대상 테넌트에 복제되었던 데이터가 자동으로 삭제되기를 원합니다. 이를 통해 동의 철회 후 데이터 정합성을 보장할 수 있습니다.

#### 인수 조건

1. WHEN 업무처리동의가 철회되면, THE Replication_Engine SHALL 대상_테넌트 스키마에서 해당 계약과 관련된 모든 복제 데이터를 삭제한다.
2. THE Replication_Engine SHALL Replication_Config에 정의된 테이블 목록의 역순으로 삭제를 수행하여 참조 무결성을 유지한다.
3. WHEN 삭제가 완료되면, THE Replication_Engine SHALL 삭제 결과(성공/실패, 삭제 건수, 대상 테이블 목록)를 로그에 기록한다.
4. IF 삭제 중 오류가 발생하면, THEN THE Replication_Engine SHALL 삭제를 중단하고 이미 삭제된 데이터를 롤백한 후 오류 내용을 로그에 기록한다.
5. THE Replication_Engine SHALL 삭제 전 대상_테넌트에서 해당 복제 데이터를 참조하는 활성 업무가 존재하는지 검증한다.
6. IF 삭제 대상 데이터를 참조하는 활성 업무가 존재하면, THEN THE Replication_Engine SHALL 삭제를 거부하고 참조 중인 업무 목록을 반환한다.

### 요구사항 3: 크로스테넌트 동시 업무 처리

**사용자 스토리:** 운영자로서, 업무처리동의된 상태에서 대상 테넌트에 접속하여 원본 테넌트와 대상 테넌트의 데이터를 한 번의 오퍼레이션으로 처리하기를 원합니다. 이를 통해 통합 청구 등의 크로스테넌트 업무를 효율적으로 수행할 수 있습니다.

#### 인수 조건

##### 옵션 1: 데이터 복제 방식

1. WHILE 업무처리동의가 유효한 상태에서, THE Cross_Tenant_Coordinator SHALL 대상_테넌트 접속 시 원본_테넌트의 복제 데이터와 대상_테넌트의 데이터를 함께 조회할 수 있도록 지원한다.
2. WHEN 크로스테넌트 변경 요청이 발생하면, THE Cross_Tenant_Coordinator SHALL 원본_테넌트의 데이터 변경은 원본_테넌트 스키마에 직접 수행한다.
3. WHEN 크로스테넌트 변경 요청이 발생하면, THE Cross_Tenant_Coordinator SHALL 원본_테넌트와 대상_테넌트의 변경을 SAGA 패턴 또는 동등한 보상 트랜잭션 메커니즘으로 관리한다.
4. IF 크로스테넌트 트랜잭션 중 한쪽 테넌트에서 오류가 발생하면, THEN THE Cross_Tenant_Coordinator SHALL 보상 트랜잭션을 실행하여 양쪽 테넌트의 데이터를 변경 전 상태로 복원한다.
5. WHEN 크로스테넌트 트랜잭션이 완료되면, THE Cross_Tenant_Coordinator SHALL 트랜잭션 결과(성공/실패/보상완료)와 각 테넌트별 처리 내역을 로그에 기록한다.

##### 옵션 2: REST API 호출 방식

6. WHILE 업무처리동의가 유효한 상태에서, THE Cross_Tenant_Coordinator SHALL 대상_테넌트에서 원본_테넌트의 데이터를 REST API를 통해 조회할 수 있도록 지원한다.
7. WHEN 크로스테넌트 변경 요청이 발생하면, THE Cross_Tenant_Coordinator SHALL 원본_테넌트의 데이터 변경을 REST API를 통해 원본_테넌트에 요청한다.
8. WHEN REST API 기반 크로스테넌트 변경 요청이 발생하면, THE Cross_Tenant_Coordinator SHALL 대상_테넌트 로컬 트랜잭션과 원본_테넌트 API 호출을 SAGA 패턴으로 조율한다.
9. IF REST API 호출이 실패하면, THEN THE Cross_Tenant_Coordinator SHALL 재시도 정책에 따라 최대 3회 재시도한 후, 실패 시 보상 트랜잭션을 실행한다.
10. IF 보상 트랜잭션 실행 중 오류가 발생하면, THEN THE Cross_Tenant_Coordinator SHALL 해당 트랜잭션을 수동 복구 대상으로 표시하고 운영자에게 알림을 발송한다.

### 요구사항 4: 공통 스키마 변경 처리

**사용자 스토리:** 운영자로서, 업무처리동의된 상태에서 원본 테넌트와 대상 테넌트의 데이터를 읽어 공통 스키마에 변경을 반영하기를 원합니다. 이를 통해 통합 청구, 수납 등의 공통 업무를 처리할 수 있습니다.

#### 인수 조건

##### 옵션 1: 데이터 복제 방식

1. WHILE 업무처리동의가 유효한 상태에서, THE Common_Schema_Processor SHALL 대상_테넌트의 복제 데이터와 원본_테넌트의 데이터를 읽어 공통_스키마에 변경을 반영한다.
2. WHEN 공통_스키마 변경 요청이 발생하면, THE Common_Schema_Processor SHALL 공통_스키마의 변경은 단일 트랜잭션으로 처리한다.
3. WHEN 공통_스키마 변경과 테넌트 스키마 변경이 동시에 필요하면, THE Common_Schema_Processor SHALL 공통_스키마 변경과 테넌트 스키마 변경을 SAGA 패턴으로 조율한다.
4. IF 공통_스키마 변경 중 오류가 발생하면, THEN THE Common_Schema_Processor SHALL 보상 트랜잭션을 실행하여 공통_스키마와 테넌트 스키마의 데이터를 변경 전 상태로 복원한다.

##### 옵션 2: REST API 호출 방식

5. WHILE 업무처리동의가 유효한 상태에서, THE Common_Schema_Processor SHALL 원본_테넌트의 데이터를 REST API를 통해 조회하고 대상_테넌트의 데이터와 함께 공통_스키마에 변경을 반영한다.
6. WHEN REST API를 통해 원본_테넌트 데이터를 조회한 후 공통_스키마를 변경하면, THE Common_Schema_Processor SHALL 공통_스키마 변경은 로컬 트랜잭션으로 처리한다.
7. WHEN 공통_스키마 변경과 원본_테넌트 데이터 변경이 동시에 필요하면, THE Common_Schema_Processor SHALL 공통_스키마 로컬 트랜잭션과 원본_테넌트 REST API 호출을 SAGA 패턴으로 조율한다.

##### 공통 (수납 처리 등)

8. WHEN 수납 처리와 같이 공통_스키마 데이터만 변경하는 경우, THE Common_Schema_Processor SHALL 단일 트랜잭션으로 처리한다.
9. THE Common_Schema_Processor SHALL 공통_스키마 변경 시 원본_테넌트와 대상_테넌트의 데이터 출처를 명확히 구분하여 기록한다.

### 요구사항 5: 복제 설정 관리

**사용자 스토리:** 운영자로서, 복제 대상 테이블과 복제 규칙을 프로그램 변경 없이 관리하기를 원합니다. 이를 통해 비즈니스 변경에 유연하게 대응할 수 있습니다.

#### 인수 조건

1. THE Replication_Config SHALL 복제 대상 테이블 목록을 외부 설정(DB 테이블 또는 설정 파일)으로 관리한다.
2. WHEN 복제 대상 테이블이 변경되면, THE Replication_Config SHALL 애플리케이션 재배포 없이 변경 사항을 반영한다.
3. THE Replication_Config SHALL 각 테이블에 대해 복제 순서, 필터 조건, PK 매핑 정보, 연관 테이블 관계를 정의할 수 있도록 지원한다.
4. WHEN Replication_Config가 변경되면, THE Replication_Config SHALL 설정 변경 이력을 기록한다.
5. IF 유효하지 않은 설정이 입력되면, THEN THE Replication_Config SHALL 설정 적용을 거부하고 유효성 검증 실패 사유를 반환한다.

### 요구사항 6: 트랜잭션 관리 및 모니터링

**사용자 스토리:** 운영자로서, 크로스테넌트 트랜잭션의 상태를 추적하고 실패한 트랜잭션을 관리하기를 원합니다. 이를 통해 시스템 안정성을 확보할 수 있습니다.

#### 인수 조건

1. THE Cross_Tenant_Coordinator SHALL 모든 크로스테넌트 트랜잭션의 상태(시작, 진행중, 성공, 실패, 보상완료, 수동복구필요)를 기록한다.
2. WHEN 트랜잭션이 수동복구필요 상태가 되면, THE Cross_Tenant_Coordinator SHALL 운영자에게 알림을 발송하고 복구에 필요한 정보(트랜잭션 ID, 실패 단계, 관련 데이터)를 제공한다.
3. THE Cross_Tenant_Coordinator SHALL 트랜잭션 처리 이력을 조회할 수 있는 인터페이스를 제공한다.
4. IF 보상 트랜잭션이 3회 연속 실패하면, THEN THE Cross_Tenant_Coordinator SHALL 해당 트랜잭션을 수동복구필요 상태로 전환한다.
