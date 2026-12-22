export enum ResponseError {
  UNAUTHORIZED,
  FORBIDDEN,
  NOT_FOUND,
  TOO_MANY_REQUESTS,
  SERVICE_UNAVAILABLE,
  // 423: the account is scheduled for deletion (ADR 0024).
  LOCKED,
  UNKNOWN,
}
