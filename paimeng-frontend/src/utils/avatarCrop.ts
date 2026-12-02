interface Point {
  x: number
  y: number
}

export function getAvatarCrop(width: number, height: number, zoom: number, center: Point) {
  const size = Math.min(width, height) / zoom
  const clamp = (value: number, max: number) => Math.min(Math.max(value, 0), max)
  return {
    x: clamp(center.x - size / 2, width - size),
    y: clamp(center.y - size / 2, height - size),
    size,
  }
}
