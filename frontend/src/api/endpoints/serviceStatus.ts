import { getShared } from '../http'
import type { ServiceStatusResponse } from '../types'

export async function fetchServiceStatus(): Promise<ServiceStatusResponse> {
  return (await getShared<ServiceStatusResponse>('/service-status')).data
}
