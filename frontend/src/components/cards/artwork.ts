// Only replace the generated demo templates. Keep uploaded images and other URLs intact.
const artwork = import.meta.glob<string>("../../assets/{covers,avatars}/*.jpg", {
  eager: true, import: "default"
});

export function demoSlug(url?: string) {
  return url?.match(/\/demo-community-v1\/posts\/([\w-]+)\/cover\.jpg(?:[?#]|$)/)?.[1];
}

export function coverFor(url?: string) {
  const slug = demoSlug(url);
  return (slug && artwork["../../assets/covers/" + slug + ".jpg"]) || url;
}

export function avatarFor(url?: string) {
  const name = url?.match(/\/demo-community-v1\/avatars\/([\w-]+)\.png(?:[?#]|$)/)?.[1];
  return (name && artwork["../../assets/avatars/" + name + ".jpg"]) || url;
}
