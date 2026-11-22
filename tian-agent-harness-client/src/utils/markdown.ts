import MarkdownIt from 'markdown-it'

// Model output and restored messages are untrusted: never enable raw HTML.
const markdown = new MarkdownIt({ html: false, breaks: true, linkify: true })
const validateLink = markdown.validateLink.bind(markdown)
markdown.validateLink = url => /^(?:https?:|mailto:|#)/iu.test(url) && validateLink(url)
markdown.renderer.rules.link_open = (tokens, index, options, _env, renderer) => {
  tokens[index].attrSet('target', '_blank')
  tokens[index].attrSet('rel', 'noopener noreferrer')
  return renderer.renderToken(tokens, index, options)
}

export function renderMarkdown(content: string): string {
  return markdown.render(content)
}
