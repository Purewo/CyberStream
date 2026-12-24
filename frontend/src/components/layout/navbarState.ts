import type { ViewState } from '../../types';

export const DESKTOP_MEDIA_QUERY = '(min-width: 768px)';

export function normalizeSearchQuery(rawQuery: string): string {
  return rawQuery.trim();
}

export function getInitialMobileSearchValue(currentView: ViewState, searchQuery: string): string {
  return currentView === 'search' ? searchQuery : '';
}

export function shouldCloseMobileSearchOnKeyDown(key: string, isComposing: boolean): boolean {
  return key === 'Escape' && !isComposing;
}

export interface NavbarViewportOverlayState {
  isMobileSearchOpen: boolean;
  showNotifications: boolean;
}

/**
 * Reconcile mobile search and desktop notification overlay states when crossing the md (768px) breakpoint.
 * - Switching to desktop (>= md) closes any active mobile search bar.
 * - Switching to mobile (< md) closes the desktop notifications panel.
 */
export function reconcileNavbarViewportState(
  state: NavbarViewportOverlayState,
  isDesktop: boolean,
): NavbarViewportOverlayState {
  if (isDesktop) {
    return {
      isMobileSearchOpen: false,
      showNotifications: state.showNotifications,
    };
  }
  return {
    isMobileSearchOpen: state.isMobileSearchOpen,
    showNotifications: false,
  };
}

export interface LatestSearchHandlers<T> {
  onStart: (normalizedQuery: string) => void;
  search: (normalizedQuery: string) => Promise<T>;
  onSuccess: (results: T, normalizedQuery: string) => void;
  onError?: (error: unknown, normalizedQuery: string) => void;
}

/**
 * Creates a race-safe search runner that trims input, rejects blank queries,
 * and ensures stale responses cannot overwrite results from a newer search.
 */
export function createLatestSearchRunner<T>(handlers: LatestSearchHandlers<T>) {
  let latestRequestId = 0;

  return async (rawQuery: string): Promise<boolean> => {
    const query = normalizeSearchQuery(rawQuery);
    if (!query) {
      return false;
    }

    const requestId = ++latestRequestId;
    handlers.onStart(query);

    try {
      const results = await handlers.search(query);
      if (requestId !== latestRequestId) {
        return false;
      }
      handlers.onSuccess(results, query);
      return true;
    } catch (error) {
      if (requestId !== latestRequestId) {
        return false;
      }
      handlers.onError?.(error, query);
      return false;
    }
  };
}
