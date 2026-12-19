package net.dreamlu.mica.net.http.common.router;

/**
 * 路径工具
 *
 * @author L.cm
 */
class PathUtils {

	/**
	 * 规范化请求路径：合并连续的 {@code /}、去掉末尾多余的 {@code /}。
	 * <p>
	 * 路由匹配与过滤器匹配必须基于同一份规范化路径，否则两者视图分裂，
	 * 攻击者可用 {@code //api/admin/users} 这类等价路径命中路由却跳过鉴权过滤器。
	 * </p>
	 *
	 * @param path 原始路径，如 "//api//admin/users/"
	 * @return 规范化后的路径，如 "/api/admin/users"；入参为空时返回 "/"
	 */
	static String normalizePath(String path) {
		if (path == null || path.isEmpty()) {
			return "/";
		}
		int len = path.length();
		StringBuilder sb = new StringBuilder(len);
		for (int i = 0; i < len; i++) {
			char c = path.charAt(i);
			if (c == '/') {
				// 连续的 '/' 只保留一个
				if (sb.length() == 0 || sb.charAt(sb.length() - 1) != '/') {
					sb.append(c);
				}
			} else {
				sb.append(c);
			}
		}
		// 去掉末尾的 '/'，但根路径 "/" 本身保留
		while (sb.length() > 1 && sb.charAt(sb.length() - 1) == '/') {
			sb.setLength(sb.length() - 1);
		}
		return sb.toString();
	}

	/**
	 * 将路径按 '/' 分割为段数组，避免 String.split 的正则开销
	 *
	 * @param path 路径，如 "/api/v1/user"
	 * @return 段数组，如 ["api", "v1", "user"]
	 */
	static String[] splitPath(String path) {
		if (path == null || path.isEmpty() || "/".equals(path)) {
			return new String[0];
		}
		// 计算段数
		int segmentCount = 0;
		int len = path.length();
		int i = (path.charAt(0) == '/') ? 1 : 0;
		while (i < len) {
			int next = path.indexOf('/', i);
			if (next < 0) {
				segmentCount++;
				break;
			}
			if (next > i) {
				segmentCount++;
			}
			i = next + 1;
		}
		// 填充段数组
		String[] segments = new String[segmentCount];
		int idx = 0;
		i = (path.charAt(0) == '/') ? 1 : 0;
		while (i < len) {
			int next = path.indexOf('/', i);
			if (next < 0) {
				segments[idx++] = path.substring(i);
				break;
			}
			if (next > i) {
				segments[idx++] = path.substring(i, next);
			}
			i = next + 1;
		}
		return segments;
	}

	/**
	 * 判断段是否为路径参数（以 { 开头且以 } 结尾）
	 *
	 * @param segment 路径段
	 * @return 是否为路径参数
	 */
	static boolean isParam(String segment) {
		return segment.length() > 2 && segment.charAt(0) == '{' && segment.charAt(segment.length() - 1) == '}';
	}

	/**
	 * 提取路径参数名
	 *
	 * @param segment 路径段，如 "{id}"
	 * @return 参数名，如 "id"
	 */
	static String extractParamName(String segment) {
		return segment.substring(1, segment.length() - 1);
	}

	/**
	 * 判断段是否为通配符
	 *
	 * @param segment 路径段
	 * @return 是否为通配符
	 */
	static boolean isWildcard(String segment) {
		return "**".equals(segment);
	}

	/**
	 * 过滤器路径模式匹配
	 *
	 * @param pattern 模式，如 "/api/**"、"/user/*"、"/user/list"
	 * @param path    请求路径
	 * @return 是否匹配
	 */
	static boolean matchPattern(String pattern, String path) {
		if ("/**".equals(pattern)) {
			return true;
		}
		if (pattern.endsWith("/**")) {
			String prefix = pattern.substring(0, pattern.length() - 3);
			return path.startsWith(prefix + "/");
		}
		if (pattern.endsWith("/*")) {
			String prefix = pattern.substring(0, pattern.length() - 2);
			if (!path.startsWith(prefix + "/")) {
				return false;
			}
			return path.indexOf('/', prefix.length() + 1) < 0;
		}
		return pattern.equals(path);
	}

}
