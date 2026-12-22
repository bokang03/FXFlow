"use client"

import { getAdminTransactions, type AdminTransactionItem } from "@/lib/api"
import { usePagedQuery } from "@/hooks/use-paged-query"

export function useAdminTransactions(params: {
  page: number
  size: number
  from: string
  to: string
}) {
  const { page, size, from, to } = params

  const { items, total, loading, isPlaceholder, error, retry } = usePagedQuery<AdminTransactionItem>({
    filterKey: [size, from, to].join("|"),
    page,
    pageSize: size,
    fetchPage: async (targetPage) => {
      const res = await getAdminTransactions({
        page: targetPage,
        size,
        from: from || undefined,
        to: to || undefined,
      })
      return { items: res.data, total: res.totalElements }
    },
  })

  return {
    items,
    totalPages: Math.max(1, Math.ceil(total / size)),
    loading,
    isPlaceholder,
    error: error ? (error instanceof Error ? error.message : "조회 실패") : null,
    retry,
  }
}
