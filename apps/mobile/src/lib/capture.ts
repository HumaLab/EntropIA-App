/**
 * Typed wrappers over the capture plugin photo commands (T3/T4).
 *
 * Plugin commands follow the plugin's own convention: the command name
 * after the pipe is snake_case, but the argument names are camelCase
 * (the plugin's `#[command]`s carry no `rename_all`, unlike the store
 * commands in `store.ts` which use snake_case args).
 */

import { invoke } from "@tauri-apps/api/core";
import { DETAIL_PREVIEW_MAX_DIMENSION } from "./photo-viewer-math";

export interface DocumentSession {
  paths: string[];
}

export interface CapturePhotoResult {
  path: string;
}

export interface ThumbnailInfo {
  path: string;
  width: number;
  height: number;
}

export interface EditedPhoto {
  path: string;
  width: number;
  height: number;
  bytes: number;
}

export interface EditCrop {
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface EditPoint {
  x: number;
  y: number;
}

export interface EditQuad {
  topLeft: EditPoint;
  topRight: EditPoint;
  bottomRight: EditPoint;
  bottomLeft: EditPoint;
}

export interface EditOptions {
  rotationDegrees?: number;
  straightenDegrees?: number;
  crop?: EditCrop;
  quad?: EditQuad;
  quality?: number;
}

/**
 * Multi-page CameraX session (Documento): captures pages in a row; «Listo»
 * ends the session and returns every captured path (absolute, inside the
 * app files dir, ready for `store_add_page`).
 */
export function captureDocumentSession(): Promise<DocumentSession> {
  return invoke<DocumentSession>("plugin:capture|capture_document_session", {});
}

/** One CameraX still for a Foto item (JPEG, no automatic crop). */
export function capturePhoto(): Promise<CapturePhotoResult> {
  return invoke<CapturePhotoResult>("plugin:capture|capture_photo", {});
}

/** Small JPEG thumbnail written to the cache dir (never a full image). */
export function thumbnailPhoto(path: string, maxDimension?: number): Promise<ThumbnailInfo> {
  return invoke<ThumbnailInfo>("plugin:capture|thumbnail_photo", {
    path,
    maxDimension: maxDimension ?? null,
  });
}

/**
 * Screen-size preview for the item/page view (T3/T4 blur fix): a natively
 * generated JPEG cached under the same `cacheDir/thumbs` dir, so the
 * `$APPCACHE/thumbs/**` asset scope keeps working. Lists keep the small
 * 512 px thumbnails; only the detail view uses this size.
 */
export function previewPhoto(path: string): Promise<ThumbnailInfo> {
  return thumbnailPhoto(path, DETAIL_PREVIEW_MAX_DIMENSION);
}

/** Native page edit (crop/straighten/rotate) into a NEW JPEG file. */
export function editPhoto(srcPath: string, options?: EditOptions): Promise<EditedPhoto> {
  return invoke<EditedPhoto>("plugin:capture|edit_photo", {
    srcPath,
    rotationDegrees: options?.rotationDegrees ?? null,
    straightenDegrees: options?.straightenDegrees ?? null,
    crop: options?.crop ?? null,
    quad: options?.quad ?? null,
    quality: options?.quality ?? null,
  });
}
