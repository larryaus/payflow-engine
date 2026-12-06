export type PaymentStatus =
  | 'CREATED'
  | 'PENDING'
  | 'PROCESSING'
  | 'SUBMITTED'
  | 'CANCELLING'
  | 'COMPLETED'
  | 'FAILED'
  | 'REJECTED'
  | 'REFUNDED';

export interface PaymentOrder {
  payment_id: string;
  from_account: string;
  to_account: string;
  amount: number; // 单位: 分
  currency: string;
  status: PaymentStatus;
  rail: 'INTERNAL' | 'NPP' | 'BECS' | 'RITS' | 'SWIFT';
  payment_method: string;
  memo?: string;
  created_at: string;
  completed_at?: string;
}

export interface CreatePaymentRequest {
  from_account: string;
  to_account: string;
  amount: number;
  currency: string;
  payment_method: string;
  memo?: string;
  callback_url?: string;
}

export interface RefundRequest {
  amount: number;
  reason: string;
}

export interface RefundOrder {
  refund_id: string;
  payment_id: string;
  amount: number;
  reason: string;
  status: 'PROCESSING' | 'COMPLETED' | 'FAILED';
  created_at: string;
  completed_at?: string;
}

export interface AccountBalance {
  account_id: string;
  account_name: string;
  available_balance: number;
  frozen_balance: number;
  currency: string;
  updated_at: string;
}

export interface AuditLogEntry {
  id: number;
  traceId: string;
  serviceName: string;
  action: string;
  resourceType: string;
  resourceId: string;
  detail: string;
  result: string;
  clientIp: string;
  createdAt: string;
}
