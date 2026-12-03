# 声绘 Sonora Studio

面向个人创作者的积分交易与订单系统。用户抢购限量积分包，模拟支付后获得积分，在创作台选择模板和模型生成插画或中文配音。宣传助手支持先审阅草案，再确认付费生成海报和口播。单独修改配音时可复用已有海报。

## 交易后端

- **限量抢购**　Redis Lua 在一次操作中校验资格和预扣库存。RocketMQ 事务消息异步建单，通过 MySQL 请求状态处理事务回查。条件扣减库存和用户／活动联合唯一索引分别控制超卖和重复下单。
- **到期释放名额**　延迟消息触发超时检查。支付和关闭都校验截止时间及待支付状态。关单时以数据库事务恢复库存并登记补偿事件，Redis 按原请求号去重。支持本地定时补扫或 XXL-JOB。
- **热点活动查询**　Caffeine、Redis 和 MySQL 分层读取，Bloom 过滤无效编号。活动更新驱动缓存失效，Redis Lua 阻止旧版本回填。热销榜每分钟按近七天已支付订单刷新。
- **作品交付**　同一事务扣积分并将作品入队。Worker 按租约领取任务，按尝试号隔离文件。文件下载校验所有者，失败按作品退点。

## 运行

需要 JDK 17 或以上、Maven、Python 3.10 或以上、MySQL 8、Redis 和 RocketMQ。图片 API 模式的 Python 依赖为 Pillow，音频 API 使用标准库。准备独立的 MySQL 库 `sonora_studio` 并向应用账户授予建表与读写权限，应用启动时执行 `src/main/resources` 中的 SQL。

为 RocketMQ 准备 `SonoraOrderTx`（TRANSACTION）和 `SonoraOrderExpiry`（DELAY）主题，启用事务回查和延迟投递。NameServer 默认为 `127.0.0.1:9876`，可用 `SONORA_MQ_NAMESERVER` 指定。消费者使用默认前缀 Sonora 的 OrderConsumer 和 ExpiryConsumer 组。

在应用进程中设置 `SONORA_DB_USER`、`SONORA_DB_PASSWORD`，按需设置 `SONORA_JDBC`、`SONORA_REDIS_HOST`、`SONORA_REDIS_PORT` 和 `SONORA_REDIS_PASSWORD`。默认启动本地补扫。使用 XXL-JOB 时，设置 `SONORA_COMMERCE_SCHEDULER=false`、`SONORA_XXL_ADMIN`、`SONORA_XXL_ADDRESS`、`SONORA_XXL_TOKEN`，并在调度中心为执行器配置任务。默认端口为 8186。

```sh
python -m pip install Pillow
mvn package
java -jar target/sonora-1.0.0.jar
```

在项目根目录启动，浏览器打开 `http://127.0.0.1:8186`。若 Python 不在 PATH 中，设置 `SONORA_MEDIA_PYTHON` 为解释器路径。

## 使用自己的模型 API

创作台分别列出图片和配音模型。宣传助手确认草案时可以为两项素材分别选模型。管理员在启动服务前通过环境变量注入兼容服务地址、密钥和模型清单，重启后生效。浏览器只读取模型名，队列只保存本次选择和生成参数。

| 环境变量 | 填写内容 |
|---|---|
| SONORA_MEDIA_API_BASE | 服务商提供的 HTTPS API 根地址，包含其版本路径（例如 /v1）。本地测试可用回环 HTTP 地址。 |
| SONORA_MEDIA_API_KEY | 服务商签发的密钥，通过环境变量或部署平台的密钥管理注入 |
| SONORA_API_IMAGE_MODELS | 服务商支持的图片模型 ID，多个用英文逗号分隔 |
| SONORA_API_AUDIO_MODELS | 服务商支持的配音模型 ID，多个用英文逗号分隔 |
| SONORA_API_VOICE | 服务商支持的音色，默认为 alloy |
| SONORA_API_IMAGE_RESPONSE_FORMAT | 提供方要求显式请求 Base64 时设为 b64_json |

在 PowerShell 中可按下面的方式交互填写。完成后，在同一个终端启动 Java 服务。密钥输入不会显示在终端或出现在命令历史中。

```powershell
$env:SONORA_MEDIA_API_BASE = Read-Host "服务商 API 根地址（含版本路径）"
$env:SONORA_API_IMAGE_MODELS = Read-Host "图片模型 ID，多个用逗号分隔"
$env:SONORA_API_AUDIO_MODELS = Read-Host "配音模型 ID，多个用逗号分隔"
$env:SONORA_MEDIA_API_KEY = [System.Net.NetworkCredential]::new('', (Read-Host "模型 API 密钥" -AsSecureString)).Password
java -jar target/sonora-1.0.0.jar
```

适配协议使用 Bearer 鉴权。图片请求走 `POST /images/generations`，读取 `data[0].b64_json`，按所选画幅裁剪并输出 PNG。配音请求走 `POST /audio/speech`，要求提供方返回 PCM WAV。只返回下载 URL、异步任务号或 MP3 的提供方需要单独适配。模型生成费用由所配置 API 账户承担。

登录后可以调用 `POST /api/works`。以下为请求示例，模型名称需替换为部署者配置的 ID。

```json
{"requestId":"cover-001","kind":"IMAGE","prompt":"A blue mountain lake at dawn","options":{"model":"your-image-model","aspect":"4:3"}}
```

相同请求号及相同参数可重试，变更模型或内容须使用新请求号。返回 HTTP 202 后查 `GET /api/works` 获取状态，成功时使用登录凭证访问返回的文件地址。作品使用的模型保存在 `options.model`，旧作品与省略模型的请求沿用本地模型。远程图片支持画幅，远程语音支持语速。随机种子与采样步数用于本地推理。

**本地推理与草案**　图片可通过 `python media/fetch_image_model.py` 准备 SD-Turbo 权重并安装 PyTorch、Diffusers 和 Transformers。音频按 CosyVoice2 上游说明安装依赖，用 `SONORA_COSY_REPO`、`SONORA_COSY_MODEL` 指定仓库及模型目录。宣传助手草案单独使用 `MINIMAX_API_KEY` 和可选 `SONORA_PLANNER_MODEL`。排版中文海报时，Linux 和 macOS 请设置 `SONORA_POSTER_FONT` 指向含中文字形的字体。

## 验证

```sh
python -m unittest discover -s acceptance -p "test_*.py"
```

媒体契约测试在回环地址启动模拟提供方，通过实际 worker 进程验证图片、音频、模型白名单和上游错误。JMeter 脚本位于 `acceptance/bench.py`，参数用 `python acceptance/bench.py --help` 查看。请使用隔离的测试库和 Redis 实例，配置 `JMETER_HOME`、`SONORA_TEST_MYSQL_CONFIG`（测试账户的 MySQL 客户端选项文件）及相应的 Redis 密码。抢购用例会创建独立测试用户并产生订单。原始压测日志、账户数据和用户作品仅保存在运行环境中。
