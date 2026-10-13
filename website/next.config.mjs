import { createMDX } from "fumadocs-mdx/next"

/** @type {import('next').NextConfig} */
const nextConfig = {
  agentRules: false,
  async rewrites() {
    return {
      beforeFiles: [
        { source: "/docs/:path*.md", destination: "/api/docs/:path*.md" },
      ],
    }
  },
}

export default createMDX()(nextConfig)
