"use client"

import { useCallback, useEffect, useRef, useState } from "react"

/** 이 시간이 지난 페이지는 저장된 내용을 먼저 보여 주고 뒤에서 다시 조회한다. */
const STALE_MS = 30_000

export interface PagedResult<T> {
  items: T[]
  total: number
}

interface CacheEntry<T> extends PagedResult<T> {
  filterKey: string
  fetchedAt: number
}

/**
 * 페이지 단위 목록 조회.
 * - 본 페이지는 화면에 머무는 동안 보관해, 다시 이동하면 요청 없이 바로 보여 준다.
 * - 현재 페이지를 받으면 다음 페이지를 미리 받아 둔다.
 * - 새 페이지를 기다리는 동안에는 직전 페이지를 유지한다(isPlaceholder).
 *
 * 보관 범위는 이 훅을 쓰는 화면뿐이다. 화면을 나가면 사라지므로 거래 후에 다시 들어오면
 * 항상 새로 조회하고, 로그아웃 후 다른 사용자에게 남지도 않는다.
 *
 * @param filterKey 탭·필터 등 목록을 결정하는 조건. 바뀌면 다른 목록으로 취급한다.
 * @param page 0부터 시작하는 페이지 번호
 */
export function usePagedQuery<T>({
  filterKey,
  page,
  pageSize,
  fetchPage,
}: {
  filterKey: string
  page: number
  pageSize: number
  fetchPage: (page: number) => Promise<PagedResult<T>>
}) {
  const [entries, setEntries] = useState<ReadonlyMap<string, CacheEntry<T>>>(() => new Map())
  const [failure, setFailure] = useState<{ key: string; error: unknown } | null>(null)
  const inFlight = useRef(new Set<string>())
  const lastShown = useRef<CacheEntry<T> | null>(null)

  const key = pageKey(filterKey, page)
  const currentKey = useRef(key)
  currentKey.current = key

  const latestFetchPage = useRef(fetchPage)
  latestFetchPage.current = fetchPage

  const load = useCallback(async (targetFilterKey: string, targetPage: number) => {
    const targetKey = pageKey(targetFilterKey, targetPage)
    if (inFlight.current.has(targetKey)) return
    inFlight.current.add(targetKey)
    try {
      const { items, total } = await latestFetchPage.current(targetPage)
      setEntries((prev) => {
        // 전체 건수가 달라졌다면 거래가 추가되어 페이지 경계가 밀린 것이므로, 같은 목록의 이전 페이지는 버린다.
        const next = new Map(
          [...prev].filter(([, entry]) => entry.filterKey !== targetFilterKey || entry.total === total)
        )
        next.set(targetKey, { items, total, filterKey: targetFilterKey, fetchedAt: Date.now() })
        return next
      })
      setFailure((prev) => (prev?.key === targetKey ? null : prev))
    } catch (error) {
      console.error("Failed to load page:", error)
      // 미리 받기가 실패한 것은 알리지 않는다. 그 페이지로 이동하면 다시 조회한다.
      if (currentKey.current === targetKey) setFailure({ key: targetKey, error })
    } finally {
      inFlight.current.delete(targetKey)
    }
  }, [])

  const current = entries.get(key)

  useEffect(() => {
    if (current) lastShown.current = current
    if (failure?.key === key) return

    if (!current || Date.now() - current.fetchedAt > STALE_MS) {
      load(filterKey, page)
      return
    }
    const hasNext = (page + 1) * pageSize < current.total
    if (hasNext && !entries.has(pageKey(filterKey, page + 1))) load(filterKey, page + 1)
  }, [current, entries, failure, filterKey, key, load, page, pageSize])

  // 실패했던 페이지를 떠났다가 돌아오면 다시 조회한다.
  useEffect(() => () => setFailure(null), [key])

  const previous = lastShown.current?.filterKey === filterKey ? lastShown.current : null
  const shown = current ?? previous
  const failed = !current && failure?.key === key

  return {
    items: failed ? [] : (shown?.items ?? []),
    total: shown?.total ?? 0,
    /** 보여 줄 내용이 아직 없음 */
    loading: !shown && !failed,
    /** 요청한 페이지를 기다리며 직전 페이지를 보여 주는 중 */
    isPlaceholder: !current && !!previous && !failed,
    /** 저장된 내용이 있으면 갱신에 실패해도 그 내용을 유지하므로 null이다. */
    error: failed ? failure.error : null,
    retry: useCallback(() => setFailure(null), []),
    refresh: useCallback(() => load(filterKey, page), [load, filterKey, page]),
  }
}

function pageKey(filterKey: string, page: number) {
  return `${filterKey}#${page}`
}
