package eai.dto;

/** index는 원본 XML의 해당 태그를 1부터 센 순번이다. */
public record OrderIssue(String code, int index) {}
