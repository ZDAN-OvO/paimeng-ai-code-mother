import { isAxiosError } from 'axios'
import request from '@/request'

export type ProfileAvatar = { mode: 'KEEP' | 'DEFAULT' } | { mode: 'UPLOAD'; file: File }

export interface ChangePasswordRequest {
  currentPassword: string
  newPassword: string
  confirmPassword: string
}

export function saveUserProfile(userName: string, avatar: ProfileAvatar) {
  const form = new FormData()
  form.append('userName', userName)
  form.append('avatarMode', avatar.mode)
  if (avatar.mode === 'UPLOAD') form.append('file', avatar.file)
  return request.post<API.BaseResponseLoginUserVO>('/user/profile', form)
}

export function changeUserPassword(body: ChangePasswordRequest) {
  return request.post<API.BaseResponseBoolean>('/user/change-password', body)
}

export function profileRequestError(error: unknown, fallback: string) {
  if (isAxiosError<{ message?: unknown }>(error)) {
    const detail = error.response?.data?.message
    if (typeof detail === 'string' && detail) return detail
  }
  return fallback
}

export type ProfileMemoryRegion = 'userPreference' | 'userPortrait'

export interface ProfileMemoryDocument {
  text: string
  version: string
}

type ProfileMemoryResponse<T> = { code: number; message?: string; data?: T }

export function getProfileMemory() {
  return request.get<ProfileMemoryResponse<Record<ProfileMemoryRegion, ProfileMemoryDocument>>>(
    '/user/profile/memory',
  )
}

export function saveProfileMemory(region: ProfileMemoryRegion, text: string, baseVersion: string) {
  return request.put<ProfileMemoryResponse<ProfileMemoryDocument & { overwritten: boolean }>>(
    `/user/profile/memory/${region}`,
    { text, baseVersion },
  )
}
