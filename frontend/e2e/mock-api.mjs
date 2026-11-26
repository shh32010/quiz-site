import http from 'node:http'

const PORT = Number(process.env.QUIZ_MOCK_API_PORT || 8080)
const HOST = '127.0.0.1'

const MOCK_KNOWLEDGE_TREE = [
  {
    id: 22,
    subjectId: 5,
    code: 'S1',
    name: 'C语言程序设计基础',
    level: 1,
    kpCount: 2,
    children: [
      {
        id: 238,
        subjectId: 5,
        code: 'S1-1',
        name: 'C语言程序结构与开发环境',
        level: 2,
        kpCount: 2,
        children: [
          {
            id: 239,
            subjectId: 5,
            code: 'S1-1.1',
            name: 'C程序基本结构与main函数',
            level: 3,
            kpCount: 2,
            children: [],
          },
        ],
      },
    ],
  },
]

const MOCK_SECTION_238 = {
  section: {
    id: 238,
    code: 'S1-1',
    name: 'C语言程序结构与开发环境',
    chapterId: 22,
    chapterCode: 'S1',
    chapterName: 'C语言程序设计基础',
    courseCode: 'S1',
    courseName: '技能一：C语言程序设计',
  },
  entries: [
    {
      nodeId: 239,
      nodeCode: 'S1-1.1',
      nodeName: 'C程序基本结构与main函数',
      revNo: 2,
      questionCount: 5,
      blocks: [
        {
          id: 's1-p1',
          t: 'p',
          imp: 'core',
          title: '程序入口约定',
          text: '一个完整的 C 语言程序必须且只能有一个 ==`main` 函数==，程序总是从 `main` 函数开始执行。',
        },
        {
          id: 's1-tbl1',
          t: 'table',
          imp: 'important',
          title: 'C 程序编译链接四阶段对比',
          headers: ['阶段', '输入文件', '输出文件', '核心动作', '常见考点说明'],
          rows: [
            ['预处理', 'hello.c', 'hello.i', '展开宏与头文件', '处理 `#include` 与 `#define`'],
            ['编译', 'hello.i', 'hello.s', '语法检查转汇编', '发现语法错误的主要阶段'],
            ['汇编', 'hello.s', 'hello.obj', '生成机器目标码', '目标文件尚不能直接运行'],
            ['链接', 'hello.obj', 'hello.exe', '合并库函数定位入口', '解析 `main` 与标准库符号'],
          ],
        },
      ],
      questions: [],
    },
  ],
  kps: [],
}

function sendJson(res, status, payload) {
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' })
  res.end(JSON.stringify(payload))
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url || '/', `http://${HOST}:${PORT}`)
  const { pathname } = url

  if (pathname === '/api/health') {
    return sendJson(res, 200, { status: 'UP', activeQuestions: 44323 })
  }
  if (pathname === '/api/announcement') {
    return sendJson(res, 200, null)
  }
  if (pathname === '/api/chapters/tree') {
    return sendJson(res, 200, [
      {
        id: 40,
        subjectId: 4,
        code: 'A1',
        name: '计算机基础知识',
        level: 1,
        questionCount: 120,
        children: [],
      },
    ])
  }
  if (pathname === '/api/chapters/40') {
    return sendJson(res, 200, { id: 40, subjectId: 4, code: 'A1', name: '计算机基础知识', level: 1 })
  }
  if (pathname === '/api/chapters/-100040') {
    return sendJson(res, 200, {
      id: -100040,
      subjectId: 4,
      parentId: 40,
      code: 'A1-综合',
      name: '综合题（未挂三级）',
      level: 3,
      virtual: true,
    })
  }
  if (pathname.startsWith('/api/chapters/')) {
    return sendJson(res, 404, { message: '章节不存在' })
  }
  if (pathname === '/api/papers') {
    return sendJson(res, 200, [
      {
        id: 280,
        name: '2024年江苏省专转本计算机真题',
        subjectId: 4,
        score: 150,
        questionCount: 80,
        suggestTime: 5400,
        availableCount: 80,
        availableScore: 150,
      },
    ])
  }
  if (pathname === '/api/papers/280') {
    return sendJson(res, 200, {
      paper: {
        id: 280,
        name: '2024年江苏省专转本计算机真题',
        subjectId: 4,
        score: 150,
        questionCount: 80,
        suggestTime: 5400,
        availableCount: 80,
        availableScore: 150,
      },
      sections: [
        { sectionNo: 1, sectionName: '一、判断题', items: 10, missing: 0, available: 10, score: 10 },
      ],
    })
  }
  if (pathname === '/api/papers/500000') {
    return sendJson(res, 502, { message: '模拟上游网关瞬时故障' })
  }
  if (pathname.startsWith('/api/papers/')) {
    return sendJson(res, 404, { message: '试卷不存在' })
  }
  if (pathname === '/api/knowledge/tree') {
    return sendJson(res, 200, MOCK_KNOWLEDGE_TREE)
  }
  if (pathname === '/api/knowledge/section/238') {
    return sendJson(res, 200, MOCK_SECTION_238)
  }
  if (pathname.startsWith('/api/knowledge/section/') || pathname.startsWith('/api/knowledge/')) {
    return sendJson(res, 404, { message: '知识点不存在' })
  }
  if (pathname === '/api/questions') {
    return sendJson(res, 200, { total: 0, rows: [], typeCounts: [] })
  }

  return sendJson(res, 404, { message: 'Not Found' })
})

server.listen(PORT, HOST, () => {
  console.log(`[mock-api] listening on http://${HOST}:${PORT}`)
})
