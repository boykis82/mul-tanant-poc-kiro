# 수정사항
- tenant a, tenant b, 공통 schema 를 모두 다른 db connection을 맺는 것으로 설계되어 있음. 공통 schema는 어디에서나 접근 가능함. 즉, tenant a 용 connection은 공통 schema에도 접근 가능