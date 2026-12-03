package com.ttt.vivm.cycle.domain.operation.model.valueobj;

public enum OperationType {
  CREATE_MODEL_VM("VM"),
  CREATE_CLONE_VM("VM"),
  START_VM("VM"),
  DESTROY_VM("VM");

  private final String resourceType;

  OperationType(String resourceType) {
    this.resourceType = resourceType;
  }

  public String resourceType() {
    return resourceType;
  }
}
